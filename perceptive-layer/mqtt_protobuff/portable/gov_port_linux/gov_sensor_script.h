#pragma once

#include "gov_sensor.h"
#include "governance_core.h"

#ifdef __cplusplus
extern "C" {
#endif

// Sensor fed by a child process that prints one JSON object per line, e.g.
//   {"temp_c": 21.5, "humidity": 60}
// Active while the process runs; it is started again when it exits. Reported as
// "script" unless the application declares a code in a GOVSENSOR line.
extern const gov_sensor_t gov_sensor_script;

// command: shell command; "{app}" is replaced by the application of the slot in use
void gov_sensor_script_configure(const char* command);
void gov_sensor_script_stop(void);

// Values beyond the per-sensor limit, for governance_hooks_t.read_telemetry
int gov_sensor_script_extra(sensor_reading_t* out, int max);

#ifdef __cplusplus
}
#endif
