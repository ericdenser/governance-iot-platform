#pragma once

#include <string>

// Gerencia credenciais Keycloak e cache de JWT
class AuthManager {
    public:

        // True if device already provisioned
        static bool isProvisioned();

        // Parse response from POST /provisioning/activate
        // Success: errase prov_token, save credentials on NVS and restart
        // Fail: fills msgOut, set AppState and return false
        static bool handleProvisioningResponse(const std::string& responseBuffer, std::string& msgOut);

        // Return valid JWT for MQTT CONNECT (username)
        static std::string getJwt();

        // Invalidate cache -> forced token renovation on next getJwt()
        // Call when broker reject by expired auth or token exp
        static void invalidateCache();

        static int getJwtRemainingSeconds();

        // Renewal margin: min(token_margin_s, 1/5 of the token lifetime), at least 30 s
        static int renewalMarginSeconds();

        static std::string getDeviceId();

        // Fetches a new token while keeping the current one if Keycloak does not answer
        static bool renew();

        // false during the jwt_retry_s wait after a failed token request
        static bool retryAllowed();


    private:

        static bool saveCredentials(const std::string& clientId, 
                                    const std::string& clientSecret);

        static bool saveToNVS(const char* key, const std::string& data);
        static std::string loadFromNVS(const char* key);


        static bool fetchJwt(std::string& jwtOut, int& expiresInOut, std::string& errOut);
        // out gets the new token even when another thread invalidates the cache meanwhile
        static bool fetchAndStore(std::string* out = nullptr);


};