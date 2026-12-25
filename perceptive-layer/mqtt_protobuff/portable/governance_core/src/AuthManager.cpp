#include "AuthManager.h"
#include "cJSON.h"
#include "AppState.h"
#include "HttpService.h"
#include "gov_rt.h"
#include <string.h>
#include <time.h>
#include <atomic>


static const char* TAG = "AuthManager";
static const char* NVS_NAMESPACE = "crypto_store";

#define JWT_CACHE_SIZE 3072
struct JwtCache {
    char   jwt[JWT_CACHE_SIZE];
    size_t len;          // 0 = cache invalido
    time_t expires_at;   // epoch de expiracao
    int32_t lifetime_s;  // expires_in of the token in the cache
};

// The event thread invalidates it while the worker reads or renews it; never held during the token request
static gov::Mutex s_cache_mutex;

// Survives deep sleep when the port has retained RAM, so a wake does not need a new token
static JwtCache& cache() {
    static JwtCache  local = {};
    static JwtCache* c = nullptr;
    if (c == nullptr) {
        void* kept = gov::port().retained_ram ? gov::port().retained_ram(sizeof(JwtCache)) : nullptr;
        c = kept ? (JwtCache*)kept : &local;
    }
    return *c;
}
#define s_jwt        (cache().jwt)
#define s_jwt_len    (cache().len)
#define s_expires_at (cache().expires_at)

// s_cache_mutex held
static int margin_locked() {
    int margin = gov::config().token_margin_s;
    int lifetime = cache().lifetime_s;
    if (lifetime > 0 && lifetime / 5 < margin) margin = lifetime / 5;
    return margin < 30 ? 30 : margin;
}

bool AuthManager::isProvisioned() {
    return !gov::kv::get_str(NVS_NAMESPACE, "client_id").empty();
}

bool AuthManager::handleProvisioningResponse(const std::string& responseBuffer, std::string& msgOut) { 
    cJSON* root = cJSON_Parse(responseBuffer.c_str());
    if (root == NULL) {
        msgOut = "Provisioning response is not valid JSON.";
        AppState::setError(ErrorCode::PROVISIONING_RESPONSE_INVALID, msgOut, {TAG, "handleProvisioningResponse"});
        return false;
    }

    auto cleanup = [&]() { if (root) cJSON_Delete(root); };

    cJSON* successNode = cJSON_GetObjectItem(root, "success");
    if (!cJSON_IsTrue(successNode)) {
        msgOut = "Provisioning response: success != true. ";
        AppState::setError(ErrorCode::PROVISIONING_RESPONSE_INVALID, msgOut, {TAG, "handleProvisioningResponse"});
        cleanup();
        return false;
    }

    cJSON* dataNode = cJSON_GetObjectItem(root, "data");
    if (!cJSON_IsObject(dataNode)) {
        msgOut = "Provisioning response: data field is not an object";
        AppState::setError(ErrorCode::PROVISIONING_RESPONSE_INVALID, msgOut, {TAG, "handleProvisioningResponse"});
        cleanup();
        return false;
    }

    cJSON* clientIdNode = cJSON_GetObjectItem(dataNode, "clientId");
    cJSON* secretNode = cJSON_GetObjectItem(dataNode, "clientSecret");
    if (!cJSON_IsString(clientIdNode) || !cJSON_IsString(secretNode)) {
        msgOut = "Provisioning response: missing clientId or clientSecret";
        AppState::setError(ErrorCode::PROVISIONING_RESPONSE_INVALID, msgOut, {TAG, "handleProvisioningResponse"});
        cleanup();
        return false;
    }

    

    std::string clientId = clientIdNode->valuestring;
    std::string clientSecret = secretNode->valuestring;

    if (!saveCredentials(clientId, clientSecret)) {
        msgOut = "Failed to save Keycloak credentials to NVS.";
        cleanup();
        return false; // saveCredentials already set AppState
    }

    // erase provisioning token
    gov::kv::erase(NVS_NAMESPACE, "prov_token");
    GLOGI(TAG, "Provisioning token erased from NVS");

    GLOGI(TAG, "Keycloak credentials saved. Reboot in 2s...");
    cleanup();

    gov::sleep_ms(2000);
    gov::port().restart();
    return true; // unreachable
    
}

void AuthManager::invalidateCache() {
    {
        gov::Lock l(s_cache_mutex);
        s_jwt_len = 0;
        s_expires_at = 0;
    }
    GLOGI(TAG, "JWT cache invalidated");
}

int AuthManager::getJwtRemainingSeconds() {
    gov::Lock l(s_cache_mutex);
    if (s_jwt_len == 0 || s_expires_at == 0) return 0;
    int remaining = (int)(s_expires_at - time(NULL));
    return remaining > 0 ? remaining : 0;
}

std::string AuthManager::getDeviceId() {
    return loadFromNVS("client_id");
}

static std::atomic<int64_t> s_last_fail_us{0};   // monotonic time of the last failed token request, 0 = none

bool AuthManager::retryAllowed() {
    int64_t failed_at = s_last_fail_us;
    return failed_at == 0 ||
           gov::now_us() - failed_at >= (int64_t)gov::config().jwt_retry_s * 1000000LL;
}

// One token request; on failure the next one waits jwt_retry_s
bool AuthManager::fetchAndStore(std::string* out) {
    std::string newJwt;
    int expiresIn = 0;
    std::string err;
    if (!fetchJwt(newJwt, expiresIn, err)) {
        s_last_fail_us = gov::now_us() | 1;
        AppState::setError(ErrorCode::HTTP_REQUEST_FAIL, err, {TAG, "getJwt"});
        GLOGW(TAG, "Token nao obtido: nova tentativa em %us", (unsigned)gov::config().jwt_retry_s);
        return false;
    }
    s_last_fail_us = 0;
    AppState::resolveError(ErrorCode::HTTP_REQUEST_FAIL);

    // Copia pro cache. Recusa se exceder.
    if (newJwt.length() >= JWT_CACHE_SIZE) {
        GLOGE(TAG, "JWT (%zu bytes) exceeds buffer (%d bytes)",
                 newJwt.length(), JWT_CACHE_SIZE);
        AppState::setError(ErrorCode::MEMORY_ALOCATION_FAIL,
                           "JWT too large for RTC cache",
                           {TAG, "getJwt"});
        return false;
    }
    {
        gov::Lock l(s_cache_mutex);
        memcpy(s_jwt, newJwt.data(), newJwt.length());
        s_jwt[newJwt.length()] = '\0';
        s_jwt_len    = newJwt.length();
        s_expires_at = time(NULL) + expiresIn;
        cache().lifetime_s = expiresIn;
    }
    if (out) *out = newJwt;
    GLOGI(TAG, "JWT renovado (expires_in=%ds)", expiresIn);
    return true;
}

int AuthManager::renewalMarginSeconds() {
    gov::Lock l(s_cache_mutex);
    return margin_locked();
}

bool AuthManager::renew() {
    return retryAllowed() && fetchAndStore();
}

std::string AuthManager::getJwt() {
    time_t now = time(NULL);
    {
        gov::Lock l(s_cache_mutex);
        // Safeguard: se o cache mostra tempo fora da curva, invalida e força fetch novo.
        const time_t MAX_SANE_TTL = 24 * 3600;   // 24h
        if (s_expires_at > 0 && (s_expires_at - now) > MAX_SANE_TTL) {
            GLOGW(TAG, "Cache com TTL absurdo (%llds) — provavel RTC reset. Invalidando.",
                     (long long)(s_expires_at - now));
            s_jwt_len = 0;
            s_expires_at = 0;
        }

        // same margin as the preventive refresh: a margin as long as the token would never reuse it
        if (s_jwt_len > 0 && s_expires_at > 0 && (s_expires_at - now) > margin_locked()) {
            return std::string(s_jwt, s_jwt_len);
        }
    }

    std::string fresh;
    if (retryAllowed() && fetchAndStore(&fresh)) return fresh;

    // Keycloak away: a token inside the renewal margin still connects
    gov::Lock l(s_cache_mutex);
    if (s_jwt_len > 0 && s_expires_at > time(NULL)) {
        GLOGW(TAG, "Usando o token atual (%llds restantes)", (long long)(s_expires_at - time(NULL)));
        return std::string(s_jwt, s_jwt_len);
    }
    return "";
}

bool AuthManager::saveCredentials(const std::string& clientId, const std::string& clientSecret) {
    return saveToNVS("client_id", clientId) && saveToNVS("client_secret", clientSecret);
}

bool AuthManager::saveToNVS(const char* key, const std::string& data) {
    if (!gov::kv::set_str(NVS_NAMESPACE, key, data.c_str())) {
        std::string m = "NVS set failed [key= " + std::string(key) + "]";
        AppState::setError(ErrorCode::NVS_WRITE_FAIL, m, {TAG, "saveCredentials"});
        return false;
    }
    return true;
}

std::string AuthManager::loadFromNVS(const char* key) {
    std::string value = gov::kv::get_str(NVS_NAMESPACE, key);
    if (value.empty()) {
        std::string m = "NVS failed to load [key=" + std::string(key) + "]";
        AppState::setError(ErrorCode::NVS_LOAD_FAIL, m, {TAG, "loadFromNvs"});
    }
    return value;
}


bool AuthManager::fetchJwt(std::string& jwtOut, int& expiresInOut, std::string& errOut) {
    std::string clientId = loadFromNVS("client_id");
    std::string secret = loadFromNVS("client_secret");
    if (clientId.empty() || secret.empty()) {
        errOut = "client_id or client_secret missing in NVS";
        return false;
    }

    std::string url = std::string(gov::config().keycloak_url)
                    + "/realms/" + gov::config().keycloak_realm
                    + "/protocol/openid-connect/token";

    std::string body = "grant_type=client_credentials" 
                    + std::string("&client_id=") + clientId
                    + std::string("&client_secret=") + secret;

    std::string responseBuf;

    if (!HttpService::post(url, body, responseBuf, errOut,
         "application/x-www-form-urlencoded", NULL, false)) {
        return false; // HttpService already set AppState
    }

    cJSON* root = cJSON_Parse(responseBuf.c_str());
    if (!root) { errOut = "Keycloak /token response is not a valid JSON"; return false; }

    auto cleanup = [&]() { if (root) cJSON_Delete(root); };

    cJSON* tokenNode = cJSON_GetObjectItem(root, "access_token");
    cJSON* expiresNode = cJSON_GetObjectItem(root, "expires_in");
    if (!cJSON_IsString(tokenNode) || !cJSON_IsNumber(expiresNode)) {
        errOut = "Keycloak /token response missing access_token or expires_in";
        cleanup();
        return false;
    }

    jwtOut = tokenNode->valuestring;
    expiresInOut = expiresNode->valueint;
    cleanup();
    return true;

}