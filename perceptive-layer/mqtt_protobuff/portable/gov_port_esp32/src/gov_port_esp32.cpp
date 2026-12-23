#include "gov_port_esp32.h"
#include "governance_core.h"
#include "WifiManager.h"

#include <string.h>
#include <string>
#include <sys/time.h>

#include "sdkconfig.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/semphr.h"
#include "esp_log.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "esp_sleep.h"
#include "esp_sntp.h"
#include "esp_attr.h"
#include "esp_heap_caps.h"
#include "esp_task_wdt.h"
#include "esp_wifi.h"
#include "esp_http_client.h"
#include "esp_https_ota.h"
#include "esp_ota_ops.h"
#include "esp_partition.h"
#include "esp_crt_bundle.h"
#include "mqtt_client.h"
#include "nvs_flash.h"
#include "nvs.h"
#include "soc/soc_caps.h"
#if SOC_TEMP_SENSOR_SUPPORTED
#include "driver/temperature_sensor.h"
#endif

static const char* TAG = "gov_port";

// ── log, time, restart ──────────────────────────────────────────────────────

static void p_log(gov_log_level_t level, const char* tag, const char* fmt, va_list args) {
    static const esp_log_level_t LEVELS[] = { ESP_LOG_ERROR, ESP_LOG_WARN, ESP_LOG_INFO, ESP_LOG_DEBUG };
    static const char            LETTERS[] = "EWID";
    esp_log_level_t lvl = LEVELS[level];
    if (esp_log_level_get(tag) < lvl) return;

    char line[384];
    vsnprintf(line, sizeof(line), fmt, args);
    esp_log_write(lvl, tag, "%c (%lu) %s: %s\n", LETTERS[level], (unsigned long)esp_log_timestamp(), tag, line);
}

static int64_t p_now_us()            { return esp_timer_get_time(); }
static void    p_sleep_ms(uint32_t ms) { vTaskDelay(pdMS_TO_TICKS(ms)); }
static void    p_restart()           { esp_restart(); }

// ── threads and locks ───────────────────────────────────────────────────────

struct ThreadArgs { void (*fn)(void*); void* arg; };

static void thread_main(void* p) {
    ThreadArgs a = *(ThreadArgs*)p;
    delete (ThreadArgs*)p;
    a.fn(a.arg);
    vTaskDelete(NULL);
}

static bool p_thread_start(const char* name, uint32_t stack_bytes, int priority, void (*fn)(void*), void* arg) {
    ThreadArgs* a = new ThreadArgs{fn, arg};
    if (xTaskCreate(thread_main, name, stack_bytes, a, priority, NULL) != pdPASS) {
        delete a;
        return false;
    }
    return true;
}

static gov_mutex_t p_mutex_create()             { return xSemaphoreCreateMutex(); }
static void        p_mutex_lock(gov_mutex_t m)   { xSemaphoreTake((SemaphoreHandle_t)m, portMAX_DELAY); }
static void        p_mutex_unlock(gov_mutex_t m) { xSemaphoreGive((SemaphoreHandle_t)m); }
static gov_sem_t   p_sem_create()               { return xSemaphoreCreateBinary(); }
static bool        p_sem_take(gov_sem_t s, uint32_t timeout_ms) {
    return xSemaphoreTake((SemaphoreHandle_t)s, pdMS_TO_TICKS(timeout_ms)) == pdTRUE;
}
static void        p_sem_give(gov_sem_t s)       { xSemaphoreGive((SemaphoreHandle_t)s); }

// ── key/value store (NVS) ───────────────────────────────────────────────────

static bool p_kv_init() {
    static bool done = false;
    if (done) return true;
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_LOGW(TAG, "NVS precisou ser apagada (%s)", esp_err_to_name(err));
        nvs_flash_erase();
        err = nvs_flash_init();
    }
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "Falha ao inicializar NVS: %s", esp_err_to_name(err));
        return false;
    }
    done = true;
    return true;
}

static bool p_kv_get_str(const char* ns, const char* key, char* out, size_t len) {
    nvs_handle_t h;
    if (nvs_open(ns, NVS_READONLY, &h) != ESP_OK) return false;
    esp_err_t err = nvs_get_str(h, key, out, &len);
    nvs_close(h);
    return err == ESP_OK;
}

static bool p_kv_set_str(const char* ns, const char* key, const char* value) {
    nvs_handle_t h;
    if (nvs_open(ns, NVS_READWRITE, &h) != ESP_OK) return false;
    bool ok = nvs_set_str(h, key, value) == ESP_OK && nvs_commit(h) == ESP_OK;
    nvs_close(h);
    return ok;
}

// Integers written by older firmwares are i8/i32/u32: the stored type is kept
static bool p_kv_get_int(const char* ns, const char* key, int32_t* out) {
    nvs_handle_t h;
    if (nvs_open(ns, NVS_READONLY, &h) != ESP_OK) return false;
    nvs_type_t type = NVS_TYPE_ANY;
    bool ok = false;
    if (nvs_find_key(h, key, &type) == ESP_OK) {
        switch (type) {
            case NVS_TYPE_I8:  { int8_t v;   ok = nvs_get_i8(h, key, &v)  == ESP_OK; if (ok) *out = v; break; }
            case NVS_TYPE_U8:  { uint8_t v;  ok = nvs_get_u8(h, key, &v)  == ESP_OK; if (ok) *out = v; break; }
            case NVS_TYPE_I32: { int32_t v;  ok = nvs_get_i32(h, key, &v) == ESP_OK; if (ok) *out = v; break; }
            case NVS_TYPE_U32: { uint32_t v; ok = nvs_get_u32(h, key, &v) == ESP_OK; if (ok) *out = (int32_t)v; break; }
            default: break;
        }
    }
    nvs_close(h);
    return ok;
}

static bool p_kv_set_int(const char* ns, const char* key, int32_t value) {
    nvs_handle_t h;
    if (nvs_open(ns, NVS_READWRITE, &h) != ESP_OK) return false;
    nvs_type_t type = NVS_TYPE_I32;
    nvs_find_key(h, key, &type);
    esp_err_t err;
    switch (type) {
        case NVS_TYPE_I8:  err = nvs_set_i8(h, key, (int8_t)value);    break;
        case NVS_TYPE_U8:  err = nvs_set_u8(h, key, (uint8_t)value);   break;
        case NVS_TYPE_U32: err = nvs_set_u32(h, key, (uint32_t)value); break;
        default:           err = nvs_set_i32(h, key, value);           break;
    }
    bool ok = err == ESP_OK && nvs_commit(h) == ESP_OK;
    nvs_close(h);
    return ok;
}

static bool p_kv_erase(const char* ns, const char* key) {
    nvs_handle_t h;
    if (nvs_open(ns, NVS_READWRITE, &h) != ESP_OK) return false;
    esp_err_t err = nvs_erase_key(h, key);
    nvs_commit(h);
    nvs_close(h);
    return err == ESP_OK || err == ESP_ERR_NVS_NOT_FOUND;
}

// ── network (WiFi station) ──────────────────────────────────────────────────

static void (*s_net_progress)(void) = nullptr;

static bool p_net_connect(const gov_net_config_t* cfg, void (*progress)(void)) {
    static bool inited = false;
    if (!inited) {
        WifiConfig wc;
        wc.ssid        = cfg->ssid;
        wc.password    = cfg->password;
        wc.max_retries = cfg->max_retries;
        WifiManager::init(wc);
        inited = true;
    } else {
        WifiManager::setCredentials(cfg->ssid, cfg->password);
        WifiManager::reconnect();
    }
    s_net_progress = progress;
    return WifiManager::waitForConnection([] { if (s_net_progress) s_net_progress(); });
}

static bool p_net_is_connected() { return WifiManager::isConnected(); }
static void p_net_stop()         { WifiManager::stop(); }

static void p_net_info(gov_net_info_t* out) {
    strlcpy(out->ip,   WifiManager::getIp().c_str(),         sizeof(out->ip));
    strlcpy(out->mac,  WifiManager::getMacAddress().c_str(), sizeof(out->mac));
    strlcpy(out->ssid, WifiManager::getSSID().c_str(),       sizeof(out->ssid));
    wifi_ap_record_t ap = {};
    out->rssi = (esp_wifi_sta_get_ap_info(&ap) == ESP_OK) ? ap.rssi : 0;
}

static bool p_net_gave_up()         { return WifiManager::hasFailed() && !WifiManager::isConnected(); }

static const char* p_net_fail_reason() {
    return WifiManager::failReasonToString(WifiManager::getFailReason());
}

// ── MQTT (esp-mqtt) ─────────────────────────────────────────────────────────

static esp_mqtt_client_handle_t s_mqtt = NULL;
static gov_mqtt_event_cb_t      s_mqtt_cb = nullptr;
// esp-mqtt keeps pointers to the strings of the last config
static std::string s_uri, s_client_id, s_username, s_password, s_ca, s_cert, s_key;

static void mqtt_event_handler(void*, esp_event_base_t, int32_t event_id, void* event_data) {
    esp_mqtt_event_handle_t event = (esp_mqtt_event_handle_t)event_data;
    gov_mqtt_event_t ev = {};
    ev.connect_rc = -1;

    switch ((esp_mqtt_event_id_t)event_id) {
        case MQTT_EVENT_CONNECTED:    ev.id = GOV_MQTT_CONNECTED;    break;
        case MQTT_EVENT_DISCONNECTED: ev.id = GOV_MQTT_DISCONNECTED; break;
        case MQTT_EVENT_PUBLISHED:    ev.id = GOV_MQTT_PUBLISHED; ev.msg_id = event->msg_id; break;
        case MQTT_EVENT_DATA:
            ev.id = GOV_MQTT_DATA;
            ev.topic = event->topic; ev.topic_len = (size_t)event->topic_len;
            ev.data  = event->data;  ev.data_len  = (size_t)event->data_len;
            break;
        case MQTT_EVENT_ERROR:
            ev.id = GOV_MQTT_ERROR;
            if (event->error_handle) ev.connect_rc = event->error_handle->connect_return_code;
            break;
        default:
            return;
    }
    if (s_mqtt_cb) s_mqtt_cb(&ev);
}

static const char* or_empty(const char* s) { return s ? s : ""; }

static esp_mqtt_client_config_t mqtt_config(const gov_mqtt_config_t* cfg) {
    s_uri       = or_empty(cfg->uri);
    s_client_id = or_empty(cfg->client_id);
    s_username  = or_empty(cfg->username);
    s_password  = or_empty(cfg->password);
    s_ca        = or_empty(cfg->ca_pem);
    s_cert      = or_empty(cfg->client_cert_pem);
    s_key       = or_empty(cfg->client_key_pem);

    esp_mqtt_client_config_t c = {};
    c.broker.address.uri = s_uri.c_str();
    if (!s_ca.empty()) c.broker.verification.certificate = s_ca.c_str();
    else               c.broker.verification.crt_bundle_attach = esp_crt_bundle_attach;
    if (!s_username.empty()) c.credentials.username = s_username.c_str();
    if (!s_password.empty()) c.credentials.authentication.password = s_password.c_str();
    if (!s_cert.empty())     c.credentials.authentication.certificate = s_cert.c_str();
    if (!s_key.empty())      c.credentials.authentication.key = s_key.c_str();
    c.credentials.client_id         = s_client_id.c_str();
    c.session.disable_clean_session = cfg->keep_session;
    c.buffer.size     = 4096;
    c.buffer.out_size = 4096;
    // the core drives reconnection (it needs a fresh token first)
    c.network.disable_auto_reconnect = true;
    return c;
}

static bool p_mqtt_start(const gov_mqtt_config_t* cfg, gov_mqtt_event_cb_t cb) {
    if (s_mqtt != NULL) return true;
    s_mqtt_cb = cb;
    esp_mqtt_client_config_t c = mqtt_config(cfg);
    s_mqtt = esp_mqtt_client_init(&c);
    if (s_mqtt == NULL) return false;
    esp_mqtt_client_register_event(s_mqtt, (esp_mqtt_event_id_t)MQTT_EVENT_ANY, mqtt_event_handler, NULL);
    return esp_mqtt_client_start(s_mqtt) == ESP_OK;
}

static bool p_mqtt_reconnect(const gov_mqtt_config_t* cfg) {
    if (s_mqtt == NULL) return false;
    esp_mqtt_client_config_t c = mqtt_config(cfg);
    esp_mqtt_set_config(s_mqtt, &c);
    return esp_mqtt_client_reconnect(s_mqtt) == ESP_OK;
}

static void p_mqtt_disconnect() { if (s_mqtt) esp_mqtt_client_disconnect(s_mqtt); }

static int p_mqtt_publish(const char* topic, const uint8_t* data, size_t len, int qos) {
    if (s_mqtt == NULL) return -1;
    return esp_mqtt_client_publish(s_mqtt, topic, (const char*)data, (int)len, qos, 0);
}

static int p_mqtt_subscribe(const char* topic, int qos) {
    if (s_mqtt == NULL) return -1;
    return esp_mqtt_client_subscribe(s_mqtt, topic, qos);
}

static void p_mqtt_stop() {
    if (s_mqtt == NULL) return;
    esp_mqtt_client_stop(s_mqtt);
    esp_mqtt_client_destroy(s_mqtt);
    s_mqtt = NULL;
}

// ── HTTP ────────────────────────────────────────────────────────────────────

struct HttpCtx { gov_http_body_cb_t on_body; void* ctx; };

static esp_err_t http_event_handler(esp_http_client_event_t* evt) {
    if (evt->event_id == HTTP_EVENT_ON_DATA && evt->user_data != NULL && evt->data_len > 0) {
        HttpCtx* c = (HttpCtx*)evt->user_data;
        if (c->on_body) c->on_body((const char*)evt->data, (size_t)evt->data_len, c->ctx);
    }
    return ESP_OK;
}

static bool p_http_request(const gov_http_request_t* req, gov_http_body_cb_t on_body, void* ctx,
                           int* status_out, char* err, size_t err_len) {
    HttpCtx hc = { on_body, ctx };

    esp_http_client_config_t config = {};
    config.url            = req->url;
    config.event_handler  = http_event_handler;
    config.user_data      = &hc;
    config.buffer_size    = 4096;
    config.buffer_size_tx = 4096;
    config.timeout_ms     = req->timeout_ms > 0 ? req->timeout_ms : 10000;
    if (strncmp(req->url, "https://", 8) == 0) config.crt_bundle_attach = esp_crt_bundle_attach;

    esp_http_client_handle_t client = esp_http_client_init(&config);
    if (client == NULL) {
        snprintf(err, err_len, "http client init failed");
        return false;
    }

    bool is_post = strcmp(req->method, "POST") == 0;
    esp_http_client_set_method(client, is_post ? HTTP_METHOD_POST : HTTP_METHOD_GET);
    if (is_post) {
        esp_http_client_set_post_field(client, req->body, (int)req->body_len);
        esp_http_client_set_header(client, "Content-Type", req->content_type ? req->content_type : "application/json");
    }
    if (req->authorization != NULL) esp_http_client_set_header(client, "Authorization", req->authorization);

    esp_err_t e = esp_http_client_perform(client);
    bool ok = e == ESP_OK;
    if (ok) *status_out = esp_http_client_get_status_code(client);
    else    snprintf(err, err_len, "%s", esp_err_to_name(e));
    esp_http_client_cleanup(client);
    return ok;
}

// ── firmware update (two OTA slots) ─────────────────────────────────────────

static bool ota_download(const char* url, const gov_ota_progress_t* progress, char* err, size_t err_len) {
    esp_http_client_config_t http_config = {};
    http_config.url        = url;
    http_config.timeout_ms = 10000;
    if (strncmp(url, "https", 5) == 0) {
        http_config.crt_bundle_attach = esp_crt_bundle_attach;
        http_config.transport_type    = HTTP_TRANSPORT_OVER_SSL;
    } else {
        http_config.transport_type    = HTTP_TRANSPORT_OVER_TCP;
    }

    esp_https_ota_config_t ota_config = {};
    ota_config.http_config = &http_config;

    esp_https_ota_handle_t handle = NULL;
    esp_err_t e = esp_https_ota_begin(&ota_config, &handle);
    if (e != ESP_OK) {
        snprintf(err, err_len, "Falha OTA Begin: %s", esp_err_to_name(e));
        return false;
    }

    // refused before erasing the inactive slot, which holds the rollback image
    const esp_partition_t* target = esp_ota_get_next_update_partition(NULL);
    int image_size = esp_https_ota_get_image_size(handle);
    if (target != NULL && image_size > 0 && (size_t)image_size > target->size) {
        snprintf(err, err_len, "Imagem de %d bytes maior que a particao '%s' (%lu bytes)",
                 image_size, target->label, (unsigned long)target->size);
        esp_https_ota_abort(handle);
        return false;
    }

    if (progress && progress->on_begin) progress->on_begin();
    while ((e = esp_https_ota_perform(handle)) == ESP_ERR_HTTPS_OTA_IN_PROGRESS) {
        if (progress && progress->on_progress) progress->on_progress();
        vTaskDelay(pdMS_TO_TICKS(10));
    }

    if (!esp_https_ota_is_complete_data_received(handle)) {
        snprintf(err, err_len, "Error: Download incomplete");
        esp_https_ota_abort(handle);
        return false;
    }

    e = esp_https_ota_finish(handle);
    if (e == ESP_OK) return true;
    if (e == ESP_ERR_OTA_VALIDATE_FAILED) snprintf(err, err_len, "Image validation failed, image is corrupted");
    else                                  snprintf(err, err_len, "OTA upgrade failed: %s", esp_err_to_name(e));
    return false;
}

static bool ota_pending_verify() {
    esp_ota_img_states_t state;
    return esp_ota_get_state_partition(esp_ota_get_running_partition(), &state) == ESP_OK &&
           state == ESP_OTA_IMG_PENDING_VERIFY;
}

static bool ota_mark_valid()   { return esp_ota_mark_app_valid_cancel_rollback() == ESP_OK; }
static bool ota_can_rollback() { return esp_ota_check_rollback_is_possible(); }
static void ota_mark_invalid() { esp_ota_mark_app_invalid_rollback_and_reboot(); }

static bool ota_last_invalid_slot(char* label, size_t len) {
    const esp_partition_t* p = esp_ota_get_last_invalid_partition();
    if (p == NULL) return false;
    strlcpy(label, p->label, len);
    return true;
}

static bool ota_select_previous(char* err, size_t err_len) {
    const esp_partition_t* prev = esp_ota_get_next_update_partition(NULL);
    if (prev == NULL) {
        snprintf(err, err_len, "Sem partição anterior disponível");
        return false;
    }
    esp_err_t e = esp_ota_set_boot_partition(prev);
    if (e != ESP_OK) {
        snprintf(err, err_len, "%s", esp_err_to_name(e));
        return false;
    }
    return true;
}

static bool ota_running_slot(char* label, size_t len) {
    const esp_partition_t* p = esp_ota_get_running_partition();
    if (p == NULL) return false;
    strlcpy(label, p->label, len);
    return true;
}

static const gov_ota_port_t s_ota = {
    ota_download, ota_pending_verify, ota_mark_valid, ota_can_rollback,
    ota_mark_invalid, ota_last_invalid_slot, ota_select_previous, ota_running_slot,
};

// ── reset reason, sleep, watchdog ───────────────────────────────────────────

static gov_reset_reason_t p_reset_reason() {
    switch (esp_reset_reason()) {
        case ESP_RST_POWERON:   return GOV_RESET_POWERON;
        case ESP_RST_SW:        return GOV_RESET_SW;
        case ESP_RST_PANIC:     return GOV_RESET_PANIC;
        case ESP_RST_WDT:       return GOV_RESET_WDT;
        case ESP_RST_TASK_WDT:  return GOV_RESET_TASK_WDT;
        case ESP_RST_INT_WDT:   return GOV_RESET_INT_WDT;
        case ESP_RST_BROWNOUT:  return GOV_RESET_BROWNOUT;
        case ESP_RST_DEEPSLEEP: return GOV_RESET_DEEPSLEEP;
        default:                return GOV_RESET_UNKNOWN;
    }
}

static void p_deep_sleep(uint64_t seconds) {
    esp_sleep_enable_timer_wakeup(seconds * 1000000ULL);
    esp_deep_sleep_start();
}

static bool p_woke_from_timer() { return esp_sleep_get_wakeup_cause() == ESP_SLEEP_WAKEUP_TIMER; }

static void p_wdt_init(uint32_t timeout_ms) {
    esp_task_wdt_config_t cfg = {};
    cfg.timeout_ms     = timeout_ms;
    cfg.trigger_panic  = true;
    cfg.idle_core_mask = (1 << portNUM_PROCESSORS) - 1;
    // the bootloader may have started it already
    esp_err_t err = esp_task_wdt_reconfigure(&cfg);
    if (err == ESP_ERR_NOT_FOUND || err == ESP_ERR_INVALID_STATE) err = esp_task_wdt_init(&cfg);
    if (err != ESP_OK) ESP_LOGE(TAG, "Watchdog init: %s", esp_err_to_name(err));
}

static void p_wdt_add()    { esp_task_wdt_add(NULL); }
static void p_wdt_remove() { esp_task_wdt_delete(NULL); }
static void p_wdt_feed()   { esp_task_wdt_reset(); }

// ── clock ───────────────────────────────────────────────────────────────────

static void p_set_time(int64_t epoch_s) {
    struct timeval tv = {};
    tv.tv_sec = (time_t)epoch_s;
    settimeofday(&tv, nullptr);
}

// When it does not answer in time, SNTP keeps trying in the background
static bool p_ntp_sync(const char* server, uint32_t timeout_ms, void (*progress)(void)) {
    static std::string s_server;
    if (!esp_sntp_enabled()) {
        s_server = server;
        esp_sntp_setoperatingmode(SNTP_OPMODE_POLL);
        esp_sntp_setservername(0, s_server.c_str());
        esp_sntp_init();
    } else {
        esp_sntp_restart();   // already running (e.g. after a reconnect): ask now instead of at the next hourly poll
    }
    // Reading COMPLETED resets the status to RESET, so it is read once per pass
    int64_t deadline = esp_timer_get_time() + (int64_t)timeout_ms * 1000;
    for (;;) {
        if (sntp_get_sync_status() != SNTP_SYNC_STATUS_RESET) return true;
        if (esp_timer_get_time() >= deadline) return false;
        vTaskDelay(pdMS_TO_TICKS(500));
        if (progress) progress();
    }
}

// ── memory ──────────────────────────────────────────────────────────────────

static void*  p_alloc_large(size_t bytes) { return heap_caps_calloc(1, bytes, MALLOC_CAP_SPIRAM); }
static size_t p_free_heap()               { return esp_get_free_heap_size(); }
// any 8-bit heap: with PSRAM, mbedTLS allocates there
static size_t p_largest_free_block()      { return heap_caps_get_largest_free_block(MALLOC_CAP_8BIT); }

#define RETAINED_BYTES 3200
RTC_DATA_ATTR static uint8_t s_retained[RETAINED_BYTES];

static void* p_retained_ram(size_t bytes) {
    return bytes <= sizeof(s_retained) ? s_retained : nullptr;
}

// ── telemetry buffer in flash (partition gov_tlm, type 0x40, subtype 0x01) ──

static const esp_partition_t* s_tlm = nullptr;
static gov_flash_store_t      s_tlm_store;

static bool p_tlm_read(size_t off, void* out, size_t len)          { return esp_partition_read(s_tlm, off, out, len) == ESP_OK; }
static bool p_tlm_write(size_t off, const void* data, size_t len)  { return esp_partition_write(s_tlm, off, data, len) == ESP_OK; }
static bool p_tlm_erase(size_t off) { return esp_partition_erase_range(s_tlm, off, s_tlm->erase_size) == ESP_OK; }

static const gov_flash_store_t* find_telemetry_store() {
#if CONFIG_GOV_TELEMETRY_BUFFER_FLASH
    s_tlm = esp_partition_find_first((esp_partition_type_t)0x40, (esp_partition_subtype_t)0x01, "gov_tlm");
    if (s_tlm == nullptr) return nullptr;
    s_tlm_store.size         = s_tlm->size;
    s_tlm_store.sector_size  = s_tlm->erase_size;
    s_tlm_store.read         = p_tlm_read;
    s_tlm_store.write        = p_tlm_write;
    s_tlm_store.erase_sector = p_tlm_erase;
    return &s_tlm_store;
#else
    return nullptr;
#endif
}

// ── table ───────────────────────────────────────────────────────────────────

#if SOC_TEMP_SENSOR_SUPPORTED
// Internal sensor, installed on first use; if a sensor plugin already owns it, the plugin value is used
static bool p_read_temp_c(float* out) {
    static temperature_sensor_handle_t handle = nullptr;
    static bool unavailable = false;
    if (unavailable) return false;
    if (handle == nullptr) {
        temperature_sensor_config_t cfg = TEMPERATURE_SENSOR_CONFIG_DEFAULT(10, 80);
        if (temperature_sensor_install(&cfg, &handle) != ESP_OK || temperature_sensor_enable(handle) != ESP_OK) {
            unavailable = true;
            return false;
        }
    }
    return temperature_sensor_get_celsius(handle, out) == ESP_OK;
}
#endif

const gov_port_t* gov_port_esp32(void) {
    static gov_port_t port;
    static bool ready = false;
    if (ready) return &port;

    port = {};
    port.log = p_log;
    port.now_us = p_now_us;
    port.sleep_ms = p_sleep_ms;
    port.restart = p_restart;
    port.thread_start = p_thread_start;
    port.mutex_create = p_mutex_create;
    port.mutex_lock = p_mutex_lock;
    port.mutex_unlock = p_mutex_unlock;
    port.sem_create = p_sem_create;
    port.sem_take = p_sem_take;
    port.sem_give = p_sem_give;
    port.kv_init = p_kv_init;
    port.kv_get_str = p_kv_get_str;
    port.kv_set_str = p_kv_set_str;
    port.kv_get_int = p_kv_get_int;
    port.kv_set_int = p_kv_set_int;
    port.kv_erase = p_kv_erase;
    port.net_connect = p_net_connect;
    port.net_is_connected = p_net_is_connected;
    port.net_info = p_net_info;
    port.mqtt_start = p_mqtt_start;
    port.mqtt_reconnect = p_mqtt_reconnect;
    port.mqtt_disconnect = p_mqtt_disconnect;
    port.mqtt_publish = p_mqtt_publish;
    port.mqtt_subscribe = p_mqtt_subscribe;
    port.mqtt_stop = p_mqtt_stop;

    port.http_request = p_http_request;
    port.ota = &s_ota;
    port.reset_reason = p_reset_reason;
    port.deep_sleep = p_deep_sleep;
    port.woke_from_timer = p_woke_from_timer;
    port.net_stop = p_net_stop;
    port.net_fail_reason = p_net_fail_reason;
    port.net_gave_up = p_net_gave_up;
    port.wdt_init = p_wdt_init;
    port.wdt_add = p_wdt_add;
    port.wdt_remove = p_wdt_remove;
    port.wdt_feed = p_wdt_feed;
    port.set_time = p_set_time;
    port.ntp_sync = p_ntp_sync;
    port.alloc_large = p_alloc_large;
    port.free_heap = p_free_heap;
    port.largest_free_block = p_largest_free_block;
    port.retained_ram = p_retained_ram;
    port.telemetry_store = find_telemetry_store();
#if SOC_TEMP_SENSOR_SUPPORTED
    port.read_temp_c = p_read_temp_c;
#endif
    ready = true;
    return &port;
}

void gov_config_from_kconfig(gov_config_t* cfg) {
    gov_config_defaults(cfg);
    cfg->mqtt_broker_uri            = CONFIG_GOV_MQTT_BROKER_URI;
    cfg->keycloak_url               = CONFIG_GOV_KEYCLOAK_URL;
    cfg->keycloak_realm             = CONFIG_GOV_KEYCLOAK_REALM;
    cfg->token_margin_s             = CONFIG_GOV_KC_TOKEN_MARGIN_S;
    cfg->telemetry_interval_ms      = CONFIG_GOV_TELEMETRY_INTERVAL_MS;
    cfg->status_interval_ms         = CONFIG_GOV_STATUS_INTERVAL_MS;
    cfg->max_net_retries            = CONFIG_GOV_MAX_WIFI_RETRIES;
    cfg->max_crash_count            = CONFIG_GOV_MAX_CRASH_COUNT;
    cfg->boot_timeout_s             = CONFIG_GOV_BOOT_TIMEOUT_S;
    cfg->time_refresh_every_n_boots = CONFIG_GOV_GPS_SYNC_EVERY_N_BOOTS;
    cfg->external_time_timeout_ms   = CONFIG_GOV_EXTERNAL_TIME_TIMEOUT_MS;
    cfg->ntp_server                 = CONFIG_GOV_NTP_SERVER;
#if CONFIG_GOV_TELEMETRY_BUFFER
    cfg->telemetry_buffer           = true;
    cfg->telemetry_buffer_size      = CONFIG_GOV_TELEMETRY_BUFFER_SIZE;
#endif
#if CONFIG_GOV_FIRMWARE_DEEP_SLEEP
    cfg->deep_sleep_cycle           = true;
    cfg->deep_sleep_wake_interval_s = CONFIG_DEEP_SLEEP_WAKE_INTERVAL_S;
    cfg->deep_sleep_stall_s         = CONFIG_GOV_DEEP_SLEEP_OPERATIONAL_TIMEOUT_S;
#endif
#if CONFIG_GOV_BATTERY_HIBERNATION
    cfg->battery_hibernation        = true;
    cfg->battery_critical_mv        = CONFIG_GOV_BATTERY_CRITICAL_MV;
    cfg->battery_hysteresis_mv      = CONFIG_GOV_BATTERY_HYSTERESIS_MV;
    cfg->battery_critical_streak    = CONFIG_GOV_BATTERY_CRITICAL_STREAK;
    cfg->battery_wake_interval_s    = CONFIG_GOV_BATTERY_WAKE_INTERVAL_S;
#endif
}

// Drop-in entry point used by the existing firmwares
gov_err_t governance_core_init(const governance_hooks_t* hooks) {
    static gov_config_t cfg;
    gov_config_from_kconfig(&cfg);
    return governance_core_run(gov_port_esp32(), &cfg, hooks);
}
