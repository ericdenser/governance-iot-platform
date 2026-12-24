#include "gov_identity_nvs.h"

#include "esp_log.h"
#include "nvs.h"
#include "nvs_flash.h"

#define COPY_PARTITION "gov_id"
#define COPY_NAMESPACE "identity"

static const char* TAG = "Identity";

static bool open_main(void) {
    esp_err_t err = nvs_flash_init();
    if (err != ESP_OK) ESP_LOGE(TAG, "NVS nao abre: %s", esp_err_to_name(err));
    return err == ESP_OK;
}

static bool reset_main(void) {
    ESP_LOGW(TAG, "NVS apagada para restaurar a copia da identidade");
    return nvs_flash_erase() == ESP_OK && nvs_flash_init() == ESP_OK;
}

static bool get_str(const char* part, const char* ns, const char* key, char* out, size_t len) {
    nvs_handle_t h;
    if (nvs_open_from_partition(part, ns, NVS_READONLY, &h) != ESP_OK) return false;
    esp_err_t err = nvs_get_str(h, key, out, &len);
    nvs_close(h);
    return err == ESP_OK;
}

static bool set_str(const char* part, const char* ns, const char* key, const char* value) {
    nvs_handle_t h;
    if (nvs_open_from_partition(part, ns, NVS_READWRITE, &h) != ESP_OK) return false;
    bool ok = nvs_set_str(h, key, value) == ESP_OK && nvs_commit(h) == ESP_OK;
    nvs_close(h);
    return ok;
}

static bool main_get(const char* ns, const char* key, char* out, size_t len) {
    return get_str(NVS_DEFAULT_PART_NAME, ns, key, out, len);
}

static bool main_set(const char* ns, const char* key, const char* value) {
    return set_str(NVS_DEFAULT_PART_NAME, ns, key, value);
}

static bool open_copy(bool may_erase) {
    esp_err_t err = nvs_flash_init_partition(COPY_PARTITION);
    if (may_erase && (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND)) {
        nvs_flash_erase_partition(COPY_PARTITION);
        err = nvs_flash_init_partition(COPY_PARTITION);
    }
    return err == ESP_OK;
}

static bool copy_get(const char* key, char* out, size_t len) {
    return get_str(COPY_PARTITION, COPY_NAMESPACE, key, out, len);
}

static bool copy_set(const char* key, const char* value) {
    return set_str(COPY_PARTITION, COPY_NAMESPACE, key, value);
}

const gov_identity_io_t* gov_identity_nvs(void) {
    static const gov_identity_io_t io = { open_main, reset_main, main_get, main_set, open_copy, copy_get, copy_set };
    return &io;
}
