// Device firmware for Linux boards: the core on the Linux port, with one sensor
// fed by a script.
//   gov-linux [home]                    run (home defaults to $GOV_HOME or /var/lib/governance)
//   gov-linux set <ns> <key> <value>    write a stored value (provisioning)
// With a provisioning token stored and no credentials yet, it registers itself first.

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <map>
#include <string>
#include <unistd.h>

#include "cJSON.h"
#include "governance_core.h"
#include "gov_port_linux.h"
#include "gov_sensor_script.h"

// home/config: one "key = value" per line, '#' starts a comment
static std::map<std::string, std::string> read_config(const std::string& file) {
    std::map<std::string, std::string> cfg;
    FILE* f = fopen(file.c_str(), "r");
    if (!f) return cfg;
    char line[512];
    while (fgets(line, sizeof(line), f)) {
        std::string s = line;
        size_t hash = s.find('#');
        if (hash != std::string::npos) s = s.substr(0, hash);
        size_t eq = s.find('=');
        if (eq == std::string::npos) continue;
        auto trim = [](std::string v) {
            size_t a = v.find_first_not_of(" \t\r\n");
            size_t b = v.find_last_not_of(" \t\r\n");
            return a == std::string::npos ? std::string() : v.substr(a, b - a + 1);
        };
        cfg[trim(s.substr(0, eq))] = trim(s.substr(eq + 1));
    }
    fclose(f);
    return cfg;
}

static std::map<std::string, std::string> s_cfg;

static const char* text(const char* key, const char* fallback) {
    auto it = s_cfg.find(key);
    return it != s_cfg.end() && !it->second.empty() ? it->second.c_str() : fallback;
}

static long number(const char* key, long fallback) {
    auto it = s_cfg.find(key);
    return it != s_cfg.end() && !it->second.empty() ? atol(it->second.c_str()) : fallback;
}

static std::string stored(const gov_port_t* port, const char* ns, const char* key) {
    char buf[256] = "";
    return port->kv_get_str(ns, key, buf, sizeof(buf)) ? std::string(buf) : std::string();
}

// Board name as the system reports it, limited to what the platform accepts
static std::string hardware_model() {
    std::string raw;
    for (const char* file : {"/proc/device-tree/model", "/sys/class/dmi/id/product_name"}) {
        FILE* f = fopen(file, "r");
        if (!f) continue;
        char buf[128] = "";
        size_t n = fread(buf, 1, sizeof(buf) - 1, f);
        fclose(f);
        raw.assign(buf, strnlen(buf, n));
        if (!raw.empty()) break;
    }
    std::string model;
    for (char c : raw) {
        bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
               || strchr(" ._()+/-", c) != nullptr;
        if (ok && c != '\0' && model.size() < 64) model += c;
    }
    while (!model.empty() && model.back() == ' ') model.pop_back();
    return model;
}

static void collect(const char* data, size_t len, void* ctx) {
    ((std::string*)ctx)->append(data, len);
}

enum class Activation { DONE, RETRY, REFUSED };

static Activation activate_once(const gov_port_t* port, const std::string& api_url,
                                const std::string& device_id, const std::string& token) {
    gov_net_info_t net = {};
    port->net_info(&net);

    cJSON* req = cJSON_CreateObject();
    cJSON_AddStringToObject(req, "provisioningToken", token.c_str());
    cJSON_AddStringToObject(req, "deviceId", device_id.c_str());
    cJSON_AddStringToObject(req, "macAddress", net.mac);
    std::string model = hardware_model();
    if (!model.empty()) cJSON_AddStringToObject(req, "hardwareModel", model.c_str());
    char* body = cJSON_PrintUnformatted(req);
    cJSON_Delete(req);

    std::string url = api_url + "/provisioning/activate";
    gov_http_request_t http = {};
    http.method       = "POST";
    http.url          = url.c_str();
    http.content_type = "application/json";
    http.body         = body;
    http.body_len     = strlen(body);
    http.timeout_ms   = 15000;

    std::string response;
    int status = 0;
    char err[128] = "";
    bool sent = port->http_request(&http, collect, &response, &status, err, sizeof(err));
    cJSON_free(body);

    if (!sent) {
        fprintf(stderr, "activation: %s unreachable (%s)\n", url.c_str(), err);
        return Activation::RETRY;
    }
    if (status >= 500) {
        fprintf(stderr, "activation: server answered %d\n", status);
        return Activation::RETRY;
    }
    if (status < 200 || status >= 300) {
        fprintf(stderr, "activation refused (%d): %s\n", status, response.c_str());
        return Activation::REFUSED;
    }

    cJSON* root = cJSON_Parse(response.c_str());
    cJSON* data = cJSON_GetObjectItem(root, "data");
    cJSON* id   = cJSON_GetObjectItem(data, "clientId");
    cJSON* key  = cJSON_GetObjectItem(data, "clientSecret");
    bool saved = cJSON_IsString(id) && cJSON_IsString(key)
              && port->kv_set_str("crypto_store", "client_id", id->valuestring)
              && port->kv_set_str("crypto_store", "client_secret", key->valuestring);
    cJSON_Delete(root);
    if (!saved) {
        fprintf(stderr, "activation: unexpected answer from the platform\n");
        return Activation::REFUSED;
    }

    port->kv_erase("crypto_store", "prov_token");
    port->kv_set_int("crypto_store", "prov_announce", 1);
    fprintf(stderr, "activation: device registered (%s)\n", model.empty() ? "model unknown" : model.c_str());
    return Activation::DONE;
}

// Trades the one-time token for the device credentials on the first start
static bool activate(const gov_port_t* port, const char* api_url) {
    if (!stored(port, "crypto_store", "client_id").empty()) return true;

    std::string token     = stored(port, "crypto_store", "prov_token");
    std::string device_id = stored(port, "crypto_store", "device_id");
    if (token.empty() || device_id.empty()) return true;   // the core reports what is missing

    if (api_url[0] == '\0' || port->http_request == nullptr) {
        fprintf(stderr, "activation: api_url missing in the config file\n");
        return false;
    }

    while (true) {
        gov_net_config_t net = {};
        net.max_retries = 10;
        if (port->net_connect(&net, nullptr)) {
            Activation result = activate_once(port, api_url, device_id, token);
            if (result == Activation::DONE) return true;
            if (result == Activation::REFUSED) return false;
        } else {
            fprintf(stderr, "activation: waiting for the network\n");
        }
        sleep(10);
    }
}

int main(int argc, char** argv) {
    const char* env_home = getenv("GOV_HOME");
    std::string home = env_home ? env_home : "/var/lib/governance";

    if (argc >= 5 && strcmp(argv[1], "set") == 0) {
        const gov_port_t* port = gov_port_linux(home.c_str());
        port->kv_init();
        bool ok = port->kv_set_str(argv[2], argv[3], argv[4]);
        printf("%s %s/%s\n", ok ? "saved" : "FAILED", argv[2], argv[3]);
        return ok ? 0 : 1;
    }
    if (argc >= 2) home = argv[1];

    const gov_port_t* port = gov_port_linux(home.c_str());
    gov_port_linux_boot_check();
    gov_port_linux_on_restart(gov_sensor_script_stop);

    // the core expects network credentials in storage; here the system owns the link
    char probe[8];
    if (!port->kv_get_str("crypto_store", "wifi_ssid", probe, sizeof(probe))) {
        port->kv_set_str("crypto_store", "wifi_ssid", "system");
    }

    s_cfg = read_config(home + "/config");

    if (!activate(port, text("api_url", ""))) {
        // keeps the service manager from retrying a refused token in a tight loop
        sleep(60);
        return 1;
    }

    gov_config_t cfg;
    gov_config_defaults(&cfg);
    cfg.mqtt_broker_uri       = text("mqtt_broker_uri", cfg.mqtt_broker_uri);
    cfg.keycloak_url          = text("keycloak_url", cfg.keycloak_url);
    cfg.keycloak_realm        = text("keycloak_realm", cfg.keycloak_realm);
    cfg.token_margin_s        = (int)number("token_margin_s", cfg.token_margin_s);
    cfg.telemetry_interval_ms = (uint32_t)number("telemetry_interval_ms", cfg.telemetry_interval_ms);
    cfg.status_interval_ms    = (uint32_t)number("status_interval_ms", cfg.status_interval_ms);
    cfg.max_crash_count       = (int)number("max_crash_count", cfg.max_crash_count);
    cfg.boot_timeout_s        = (uint32_t)number("boot_timeout_s", 0);
    // a restart on timeout only makes sense on a board that cannot be reached
    if (cfg.boot_timeout_s == 0) cfg.boot_timeout_s = 0xFFFFFFFFu / 1000;

    gov_sensor_script_configure(text("app_cmd", "python3 -u {app}"));
    gov_sensor_register(&gov_sensor_script);

    governance_hooks_t hooks = {};
    hooks.read_telemetry = gov_sensor_script_extra;

    gov_err_t err = governance_core_run(port, &cfg, &hooks);
    fprintf(stderr, "governance_core_run returned 0x%x\n", (unsigned)err);
    return 1;
}
