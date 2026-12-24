#include "Platform.h"

#include "esp_log.h"
#include "gov_identity_nvs.h"
#include "sdkconfig.h"

static const char* TAG = "Platform";
static gov_platform_t s_stored;
static bool s_has_stored = false;
static char s_api[GOV_PLATFORM_VALUE_MAX] = "";

void Platform::load() {
    const gov_identity_io_t* nvs = gov_identity_nvs();
    s_has_stored = gov_platform_load(nvs->main_get, false, &s_stored);
    if (!nvs->main_get("crypto_store", "plat_api", s_api, sizeof(s_api))) s_api[0] = '\0';
    ESP_LOGI(TAG, "%s: %s | %s | %s", s_has_stored ? "Plataforma gravada" : "Plataforma do menuconfig",
             mqttUri(), keycloakUrl(), realm());
}

const char* Platform::mqttUri()     { return s_has_stored ? s_stored.mqtt_uri     : CONFIG_GOV_MQTT_BROKER_URI; }
const char* Platform::keycloakUrl() { return s_has_stored ? s_stored.keycloak_url : CONFIG_GOV_KEYCLOAK_URL; }
const char* Platform::realm()       { return s_has_stored ? s_stored.realm        : CONFIG_GOV_KEYCLOAK_REALM; }

std::string Platform::activationUrl() {
    return std::string(s_api[0] ? s_api : CONFIG_GOV_MDM_BASE_URL) + "/provisioning/activate";
}
