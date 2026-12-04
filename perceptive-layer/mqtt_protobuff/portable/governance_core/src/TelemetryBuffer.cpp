#include "TelemetryBuffer.h"

#include <stdlib.h>
#include "gov_rt.h"
#include "SlotRing.h"

static const char* TAG = "TelemetryBuffer";

#define INTERNAL_MAX_SLOTS 30

typedef SlotRing<TelemetryBuffer::SLOT_BYTES> Ring;

static Ring              s_ring;
static gov::Mutex        s_mutex;
static bool              s_ready = false;

namespace TelemetryBuffer {

bool init(size_t capacity) {
    if (s_ready) return true;

    Ring::Slot* storage = nullptr;
    if (gov::port().alloc_large) {
        storage = (Ring::Slot*)gov::port().alloc_large(capacity * sizeof(Ring::Slot));
    }
    if (storage == nullptr) {
        capacity = capacity < INTERNAL_MAX_SLOTS ? capacity : INTERNAL_MAX_SLOTS;
        storage = (Ring::Slot*)calloc(capacity, sizeof(Ring::Slot));
        if (storage == nullptr) {
            GLOGE(TAG, "Sem memoria para o buffer de telemetria");
            return false;
        }
        GLOGW(TAG, "Sem RAM externa: buffer reduzido para %u leituras", (unsigned)capacity);
    }
    s_ring.attach(storage, capacity);
    s_ready = true;
    GLOGI(TAG, "Buffer de telemetria: %u leituras (%u KB)",
             (unsigned)capacity, (unsigned)(capacity * sizeof(Ring::Slot) / 1024));
    return true;
}

bool push(const uint8_t* data, size_t len) {
    if (!s_ready) return false;
    s_mutex.lock();
    uint32_t before = s_ring.dropped();
    bool ok = s_ring.push(data, len);
    bool overwrote = s_ring.dropped() != before;
    s_mutex.unlock();
    if (overwrote) GLOGW(TAG, "Buffer cheio: leitura mais antiga descartada (%u no total)", (unsigned)dropped());
    return ok;
}

bool peek(uint8_t* out, size_t* len, uint32_t* seq) {
    if (!s_ready) return false;
    s_mutex.lock();
    bool ok = s_ring.peek(out, len, seq);
    s_mutex.unlock();
    return ok;
}

void pop(uint32_t seq) {
    if (!s_ready) return;
    s_mutex.lock();
    s_ring.pop(seq);
    s_mutex.unlock();
}

size_t count() {
    if (!s_ready) return 0;
    s_mutex.lock();
    size_t n = s_ring.count();
    s_mutex.unlock();
    return n;
}

size_t capacity() { return s_ring.capacity(); }

uint32_t dropped() { return s_ring.dropped(); }

}  // namespace TelemetryBuffer
