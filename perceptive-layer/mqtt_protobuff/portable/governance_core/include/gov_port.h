#pragma once

// What the core needs from the hardware/OS: a board is supported by filling gov_port_t.
// Optional entries may be NULL; the core then skips that feature.

#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "gov_identity.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef int gov_err_t;          // 0 = ok (same convention as esp_err_t)
#define GOV_OK                0
#define GOV_FAIL              (-1)
#define GOV_ERR_NO_MEM        0x101
#define GOV_ERR_INVALID_ARG   0x102
#define GOV_ERR_INVALID_STATE 0x103

typedef enum { GOV_LOG_ERROR, GOV_LOG_WARN, GOV_LOG_INFO, GOV_LOG_DEBUG } gov_log_level_t;

typedef enum {
    GOV_RESET_UNKNOWN, GOV_RESET_POWERON, GOV_RESET_SW, GOV_RESET_PANIC, GOV_RESET_WDT,
    GOV_RESET_TASK_WDT, GOV_RESET_INT_WDT, GOV_RESET_BROWNOUT, GOV_RESET_DEEPSLEEP,
} gov_reset_reason_t;

typedef void* gov_mutex_t;
typedef void* gov_sem_t;

// ── Network link (WiFi, Ethernet, cellular...) ──────────────────────────────
typedef struct {
    const char* ssid;         // credentials stored by provisioning; unused by wired links
    const char* password;
    int         max_retries;
} gov_net_config_t;

typedef struct {
    char ip[46];
    char mac[18];
    char ssid[33];
    int  rssi;                // dBm; 0 = unknown
} gov_net_info_t;

// ── MQTT client ─────────────────────────────────────────────────────────────
typedef struct {
    const char* uri;
    const char* client_id;
    const char* username;
    const char* password;
    bool        keep_session;
    // TLS material, PEM. ca_pem NULL = the platform's trusted CA store
    const char* ca_pem;
    const char* client_cert_pem;
    const char* client_key_pem;
} gov_mqtt_config_t;

typedef enum { GOV_MQTT_CONNECTED, GOV_MQTT_DISCONNECTED, GOV_MQTT_PUBLISHED, GOV_MQTT_DATA, GOV_MQTT_ERROR } gov_mqtt_event_id_t;

typedef struct {
    gov_mqtt_event_id_t id;
    int         msg_id;           // PUBLISHED
    const char* topic;            // DATA (not NUL-terminated)
    size_t      topic_len;
    const char* data;             // DATA
    size_t      data_len;
    int         connect_rc;       // ERROR: CONNACK return code (4/5 = bad credentials), -1 otherwise
} gov_mqtt_event_t;

typedef void (*gov_mqtt_event_cb_t)(const gov_mqtt_event_t* ev);

// ── HTTP ────────────────────────────────────────────────────────────────────
typedef struct {
    const char* method;           // "GET" or "POST"
    const char* url;
    const char* content_type;     // NULL = none
    const char* authorization;    // NULL = none
    const char* body;
    size_t      body_len;
    int         timeout_ms;
} gov_http_request_t;

// Called once per chunk of the response body
typedef void (*gov_http_body_cb_t)(const char* data, size_t len, void* ctx);

// ── Firmware update (two image slots with rollback) ─────────────────────────
typedef struct {
    void (*on_begin)(void);       // connection open, about to write the inactive slot
    void (*on_progress)(void);    // called regularly while downloading
} gov_ota_progress_t;

typedef struct {
    // Downloads the image into the inactive slot and selects it for the next boot.
    // Does not restart. On failure writes a readable reason to err.
    bool (*download)(const char* url, const gov_ota_progress_t* progress, char* err, size_t err_len);
    // Running image still waits to be confirmed (first boot after an update)
    bool (*pending_verify)(void);
    bool (*mark_valid)(void);
    // Another valid image exists to go back to
    bool (*can_rollback)(void);
    // Invalidates the running image and restarts into the other one. Does not return on success.
    void (*mark_invalid_and_restart)(void);
    // A previous image was invalidated (by the call above or by the bootloader); label is its slot
    bool (*last_invalid_slot)(char* label, size_t len);
    // Selects the other slot for the next boot (commanded rollback). Does not restart.
    bool (*select_previous)(char* err, size_t err_len);
    // Name of the slot this image runs from
    bool (*running_slot)(char* label, size_t len);
} gov_ota_port_t;

// ── Persistent region for the telemetry buffer (a flash partition) ──────────
typedef struct {
    size_t size;                  // bytes of the region, a multiple of sector_size
    size_t sector_size;           // erase unit (4096 on ESP32)
    bool (*read)(size_t offset, void* out, size_t len);
    bool (*write)(size_t offset, const void* data, size_t len);   // only clears bits (1 -> 0)
    bool (*erase_sector)(size_t offset);                           // sets the sector back to 0xFF
} gov_flash_store_t;

typedef struct gov_port {
    // ══ Required ════════════════════════════════════════════════════════════

    void     (*log)(gov_log_level_t level, const char* tag, const char* fmt, va_list args);
    int64_t  (*now_us)(void);                       // monotonic, since boot
    void     (*sleep_ms)(uint32_t ms);              // blocks the calling thread only
    void     (*restart)(void);                      // does not return

    // fn may return (the thread then ends); priority 1 (low) .. 5 (high) is a hint
    bool        (*thread_start)(const char* name, uint32_t stack_bytes, int priority, void (*fn)(void*), void* arg);
    gov_mutex_t (*mutex_create)(void);
    void        (*mutex_lock)(gov_mutex_t m);
    void        (*mutex_unlock)(gov_mutex_t m);
    gov_sem_t   (*sem_create)(void);                // binary, starts empty
    bool        (*sem_take)(gov_sem_t s, uint32_t timeout_ms);   // false on timeout
    void        (*sem_give)(gov_sem_t s);

    // Persistent key/value store that survives restarts and updates. ns = namespace.
    bool (*kv_init)(void);                          // never erases what is there: false = cannot be read
    bool (*kv_get_str)(const char* ns, const char* key, char* out, size_t len);
    bool (*kv_set_str)(const char* ns, const char* key, const char* value);
    bool (*kv_get_int)(const char* ns, const char* key, int32_t* out);
    bool (*kv_set_int)(const char* ns, const char* key, int32_t value);
    bool (*kv_erase)(const char* ns, const char* key);

    // Blocks until the link is up or the attempt failed. progress may be NULL.
    bool (*net_connect)(const gov_net_config_t* cfg, void (*progress)(void));
    bool (*net_is_connected)(void);
    void (*net_info)(gov_net_info_t* out);

    // One client. Reconnection is driven by the core (no automatic retry here).
    bool (*mqtt_start)(const gov_mqtt_config_t* cfg, gov_mqtt_event_cb_t cb);
    bool (*mqtt_reconnect)(const gov_mqtt_config_t* cfg);    // new credentials + connect again
    void (*mqtt_disconnect)(void);
    int  (*mqtt_publish)(const char* topic, const uint8_t* data, size_t len, int qos);   // msg id, < 0 on failure
    int  (*mqtt_subscribe)(const char* topic, int qos);                                   // msg id, < 0 on failure
    void (*mqtt_stop)(void);

    // ══ Optional (NULL = this hardware cannot do it) ════════════════════════

    // Needed by JWT auth. Returns false when the request could not be made.
    bool (*http_request)(const gov_http_request_t* req, gov_http_body_cb_t on_body, void* ctx,
                         int* status_out, char* err, size_t err_len);

    const gov_ota_port_t* ota;                      // NULL = UPDATE and FIRMWARE_ROLLBACK are refused

    gov_reset_reason_t (*reset_reason)(void);       // NULL = crash counting is off

    void (*deep_sleep)(uint64_t seconds);           // does not return. NULL = DEEP_SLEEP refused
    bool (*woke_from_timer)(void);                  // this boot is a wake from deep_sleep()

    void (*net_stop)(void);                         // turn the radio off before sleeping
    const char* (*net_fail_reason)(void);           // text for the last net_connect() failure
    bool (*net_gave_up)(void);                      // link lost and the driver stopped retrying it. NULL = never

    void (*wdt_init)(uint32_t timeout_ms);
    void (*wdt_add)(void);                          // watch the calling thread
    void (*wdt_remove)(void);
    void (*wdt_feed)(void);

    void (*set_time)(int64_t epoch_s);              // set the wall clock read by time()
    bool (*ntp_sync)(const char* server, uint32_t timeout_ms, void (*progress)(void));
    int64_t (*wall_ms)(void);                       // wall clock in epoch ms; NULL = gettimeofday()

    void*  (*alloc_large)(size_t bytes);            // external RAM when there is some; NULL = use malloc
    size_t (*free_heap)(void);
    size_t (*largest_free_block)(void);
    // Zeroed block that survives deep sleep (not power loss); same pointer on every call
    void*  (*retained_ram)(size_t bytes);

    // On-chip temperature in Celsius, false when unreadable right now. NULL = this hardware has no sensor
    bool   (*read_temp_c)(float* celsius);

    // Telemetry kept here survives restarts, deep sleep and power loss. NULL = the buffer stays in RAM
    const gov_flash_store_t* telemetry_store;

    // Second copy of the identity, outside the main store. NULL = none; a store that does not open is never erased
    const gov_identity_io_t* identity;
} gov_port_t;

#ifdef __cplusplus
}
#endif
