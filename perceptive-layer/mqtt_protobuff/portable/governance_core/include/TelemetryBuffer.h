#pragma once

#include <stddef.h>
#include <stdint.h>

// Encoded telemetry kept while MQTT is down, sent oldest first when it is back
namespace TelemetryBuffer {

constexpr size_t SLOT_BYTES = 512;   // encoded message; the slot also keeps when it was taken

// External RAM when the port has it; otherwise the capacity is reduced
bool     init(size_t capacity);
// taken_us: monotonic time of the reading; has_time: it was encoded with a valid wall clock
bool     push(const uint8_t* data, size_t len, int64_t taken_us, bool has_time);
bool     peek(uint8_t* out, size_t* len, uint32_t* seq, int64_t* taken_us, bool* has_time);
void     pop(uint32_t seq);
size_t   count();
size_t   capacity();
uint32_t dropped();

}  // namespace TelemetryBuffer
