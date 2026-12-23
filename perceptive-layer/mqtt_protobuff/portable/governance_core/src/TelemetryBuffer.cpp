#include "TelemetryBuffer.h"

#include <stdlib.h>
#include <string.h>
#include "gov_rt.h"
#include "SlotRing.h"
#include "FlashRing.h"

static const char* TAG = "TelemetryBuffer";

#define INTERNAL_MAX_SLOTS 30

// Each record: taken_us (8 bytes), has_time (1 byte), then the encoded message
#define HEADER_BYTES 9
typedef SlotRing<TelemetryBuffer::SLOT_BYTES + HEADER_BYTES> Ring;

static Ring              s_ring;
static gov::Mutex        s_mutex;
static bool              s_ready = false;
static FlashRing         s_flash;
static bool              s_in_flash = false;
static uint32_t          s_boot = 0;       // this boot, to tell readings of earlier boots apart
static uint32_t          s_untimed = 0;    // discarded: no valid time and taken in an earlier boot

namespace TelemetryBuffer {

static bool init_flash() {
    const gov_flash_store_t* store = gov::port().telemetry_store;
    if (store == nullptr) return false;
    if (!s_flash.attach(store)) {
        GLOGW(TAG, "Regiao de telemetria na flash inutilizavel: buffer na RAM");
        return false;
    }
    s_boot = (uint32_t)gov::kv::get_int("main_store", "tlm_boot", 0) + 1;
    gov::kv::set_int("main_store", "tlm_boot", (int32_t)s_boot);
    s_in_flash = true;
    s_ready = true;
    GLOGI(TAG, "Buffer de telemetria na flash: %u leituras, %u guardadas de antes",
          (unsigned)s_flash.capacity(), (unsigned)s_flash.count());
    return true;
}

bool persistent() { return s_in_flash; }

bool init(size_t capacity) {
    if (s_ready) return true;
    if (init_flash()) return true;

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

bool push(const uint8_t* data, size_t len, int64_t taken_us, bool has_time) {
    if (s_in_flash) {
        s_mutex.lock();
        bool ok = s_flash.push(data, len, {taken_us, s_boot, has_time});
        s_mutex.unlock();
        if (!ok) GLOGW(TAG, "Leitura de %u bytes nao gravada na flash", (unsigned)len);
        return ok;
    }
    if (!s_ready || len > SLOT_BYTES) return false;
    static uint8_t record[SLOT_BYTES + HEADER_BYTES];   // guarded by s_mutex
    s_mutex.lock();
    memcpy(record, &taken_us, 8);
    record[8] = has_time ? 1 : 0;
    memcpy(record + HEADER_BYTES, data, len);
    uint32_t before = s_ring.dropped();
    bool ok = s_ring.push(record, len + HEADER_BYTES);
    bool overwrote = s_ring.dropped() != before;
    s_mutex.unlock();
    if (overwrote) GLOGW(TAG, "Buffer cheio: leitura mais antiga descartada (%u no total)", (unsigned)dropped());
    return ok;
}

bool peek(uint8_t* out, size_t* len, uint32_t* seq, int64_t* taken_us, bool* has_time) {
    if (s_in_flash) {
        FlashRing::Meta m;
        uint32_t discarded = 0;
        bool ok;
        s_mutex.lock();
        // the uptime of an earlier boot says nothing about when it was read
        while ((ok = s_flash.peek(out, len, seq, &m)) && !m.has_time && m.boot != s_boot) {
            s_flash.pop(*seq);
            discarded++;
        }
        s_mutex.unlock();
        if (discarded) {
            s_untimed += discarded;
            GLOGW(TAG, "%u leitura(s) de um boot anterior sem hora valida descartada(s) (%u no total)",
                  (unsigned)discarded, (unsigned)s_untimed);
        }
        if (ok) { *taken_us = m.taken_us; *has_time = m.has_time; }
        return ok;
    }
    if (!s_ready) return false;
    static uint8_t record[SLOT_BYTES + HEADER_BYTES];   // guarded by s_mutex
    size_t record_len = 0;
    s_mutex.lock();
    bool ok = s_ring.peek(record, &record_len, seq) && record_len >= HEADER_BYTES;
    if (ok) {
        memcpy(taken_us, record, 8);
        *has_time = record[8] != 0;
        *len = record_len - HEADER_BYTES;
        memcpy(out, record + HEADER_BYTES, *len);
    }
    s_mutex.unlock();
    return ok;
}

void pop(uint32_t seq) {
    if (s_in_flash) { s_mutex.lock(); s_flash.pop(seq); s_mutex.unlock(); return; }
    if (!s_ready) return;
    s_mutex.lock();
    s_ring.pop(seq);
    s_mutex.unlock();
}

size_t count() {
    if (s_in_flash) { s_mutex.lock(); size_t n = s_flash.count(); s_mutex.unlock(); return n; }
    if (!s_ready) return 0;
    s_mutex.lock();
    size_t n = s_ring.count();
    s_mutex.unlock();
    return n;
}

size_t capacity() { return s_in_flash ? s_flash.capacity() : s_ring.capacity(); }

uint32_t dropped() { return s_in_flash ? s_flash.dropped() + s_untimed : s_ring.dropped(); }

}  // namespace TelemetryBuffer
