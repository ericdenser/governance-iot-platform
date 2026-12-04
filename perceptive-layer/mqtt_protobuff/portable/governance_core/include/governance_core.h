#pragma once

#include <stddef.h>
#include <stdbool.h>
#include <stdint.h>
#include <time.h>
#include "gov_port.h"
#include "gov_config.h"

#ifdef __cplusplus
extern "C" {
#endif

// Max sensor readings per telemetry publish (TELEMETRY_MAX_READINGS in the proto is 16)
#define GOVERNANCE_MAX_READINGS 16

// One sensor reading: key (channel name) + float value
typedef struct {
    char key[16];
    float value;
} sensor_reading_t;

// Hooks the firmware implements. All optional: NULL keeps the default behavior.
typedef struct {

    // Legacy: ignored when sensor plugins are registered (gov_sensor.h)
    // Returns a CSV with the detected sensors, NULL or "" when there is none
    const char* (*sensor_discovery)(void);

    // Called every telemetry interval. Fills out[] and returns how many readings.
    // With plugins registered, these readings are appended after theirs.
    int (*read_telemetry)(sensor_reading_t* out, int max);

    // Time sources, all independent. None = NTP when the port has it, else unsynced.
    time_t   (*get_persisted_time)(void);              // RTC; 0 = no valid time
    void     (*persist_time)(time_t epoch);            // write the RTC after a sync
    time_t   (*get_external_time)(uint32_t timeout_ms);   // GPS etc; 0 = timeout

    // Battery level in mV, 0 = not available. Called about once a minute.
    uint32_t (*get_battery_mv)(void);

    void (*display_lcd)(int width, int height);

    // Transition: state = DeviceState, detail = NULL. Error: state = ErrorCode, detail = msg.
    // Runs on the thread that changed the state: must be quick and thread-safe.
    void (*on_state_change)(const char* state, const char* detail, bool is_error);

} governance_hooks_t;

// Runs the core on the given hardware port. Blocking: returns only when the
// port or the hooks are invalid. cfg may be NULL (gov_config_defaults()).
gov_err_t governance_core_run(const gov_port_t* port, const gov_config_t* cfg, const governance_hooks_t* hooks);

// Same, with the port and settings of the platform the firmware is built for.
// Implemented by the port component (e.g. gov_port_esp32), not by the core.
gov_err_t governance_core_init(const governance_hooks_t* hooks);

#ifdef __cplusplus
}
#endif
