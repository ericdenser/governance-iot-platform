#pragma once

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Runtime settings of the core. Start from gov_config_defaults() and override.
typedef struct {
    const char* mqtt_broker_uri;
    const char* keycloak_url;
    const char* keycloak_realm;
    int         token_margin_s;            // renew the JWT this long before it expires
    uint32_t    jwt_retry_s;               // wait this long after a failed token request before the next one

    uint32_t telemetry_interval_ms;
    uint32_t status_interval_ms;
    bool     telemetry_buffer;             // keep readings while MQTT is down
    uint32_t telemetry_buffer_size;

    int      max_net_retries;
    int      max_crash_count;              // crashes in a row before the image is invalidated
    uint32_t boot_timeout_s;               // restart (or sleep) if still running after this

    int         time_refresh_every_n_boots;   // external time source refresh, 0 = never
    uint32_t    external_time_timeout_ms;
    const char* ntp_server;

    bool     deep_sleep_cycle;             // publish once, then sleep (needs port->deep_sleep)
    uint32_t deep_sleep_wake_interval_s;
    uint32_t deep_sleep_stall_s;           // awake in the cycle this long with nothing sent: sleep anyway

    bool     battery_hibernation;          // needs hooks.get_battery_mv and port->deep_sleep
    uint32_t battery_critical_mv;
    uint32_t battery_hysteresis_mv;
    int      battery_critical_streak;
    uint32_t battery_wake_interval_s;

    uint32_t wifi_switch_broker_timeout_s; // WIFI_SWITCH: new network must reach the broker within this
    uint32_t platform_switch_timeout_s;    // PLATFORM_SET: token and broker of the new address within this, with network
} gov_config_t;

void gov_config_defaults(gov_config_t* cfg);

#ifdef __cplusplus
}
#endif
