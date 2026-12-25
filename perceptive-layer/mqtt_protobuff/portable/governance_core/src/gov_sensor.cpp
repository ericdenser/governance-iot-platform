#include "gov_sensor.h"

#include <stdio.h>
#include <string.h>
#include "gov_rt.h"

static const char* TAG = "GovSensor";

#define STALE_FACTOR      3
#define SAMPLER_TICK_MS   100
#define HOTPLUG_PERIOD_US (30LL * 1000000)

struct Slot {
    const gov_sensor_t* sensor;
    uint32_t            flags;
    bool                active;
    int                 count;
    gov_reading_t       readings[GOV_SENSOR_MAX_READINGS];
    int64_t             sampled_us;   // 0 = never sampled
    int64_t             next_us;
};

static Slot              s_slots[GOV_SENSOR_MAX];
static int               s_count      = 0;
static bool              s_discovered = false;
static bool              s_sampler    = false;
static int64_t           s_next_rescan_us = 0;
static char              s_csv[GOV_SENSOR_MAX * 25] = "";
static gov::Mutex        s_mutex;

// registration runs single-threaded before the port is bound
static void lock()   { if (gov::bound()) s_mutex.lock(); }
static void unlock() { if (gov::bound()) s_mutex.unlock(); }

static bool valid_code(const char* code) {
    if (code == nullptr) return false;
    size_t len = strlen(code);
    if (len == 0 || len > 24) return false;
    for (size_t i = 0; i < len; i++) {
        char c = code[i];
        if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) return false;
    }
    return true;
}

static Slot* find(const char* code) {
    for (int i = 0; i < s_count; i++) {
        if (strcmp(s_slots[i].sensor->code, code) == 0) return &s_slots[i];
    }
    return nullptr;
}

static void sample(Slot& slot, int64_t now_us) {
    gov_reading_t tmp[GOV_SENSOR_MAX_READINGS] = {};
    int n = slot.sensor->read ? slot.sensor->read(tmp, GOV_SENSOR_MAX_READINGS) : 0;
    if (n < 0) n = 0;
    if (n > GOV_SENSOR_MAX_READINGS) n = GOV_SENSOR_MAX_READINGS;

    lock();
    memcpy(slot.readings, tmp, sizeof(tmp));
    slot.count      = n;
    slot.sampled_us = now_us;
    unlock();
}

static bool is_stale(const Slot& slot, int64_t now_us) {
    if (slot.sampled_us == 0) return true;
    int64_t max_age_us = (int64_t)slot.sensor->sample_period_ms * 1000 * STALE_FACTOR;
    return now_us - slot.sampled_us > max_age_us;
}

void gov_sensors_sample_due(int64_t now_us) {
    for (int i = 0; i < s_count; i++) {
        Slot& slot = s_slots[i];
        if (!slot.active || slot.sensor->sample_period_ms == 0 || now_us < slot.next_us) continue;
        sample(slot, now_us);
        slot.next_us = now_us + (int64_t)slot.sensor->sample_period_ms * 1000;
    }
}

static void rebuild_csv() {
    lock();
    s_csv[0] = '\0';
    size_t used = 0;
    for (int i = 0; i < s_count; i++) {
        if (!s_slots[i].active || (s_slots[i].flags & GOV_SENSOR_DERIVED)) continue;
        int n = snprintf(s_csv + used, sizeof(s_csv) - used, "%s%s", used ? "," : "", s_slots[i].sensor->code);
        if (n < 0 || (size_t)n >= sizeof(s_csv) - used) break;
        used += (size_t)n;
    }
    unlock();
}

// Runs init() and marks the slot active with an empty cache
static bool activate(Slot& slot, int64_t now_us) {
    const gov_sensor_t* s = slot.sensor;
    if (s->init != nullptr) {
        gov_err_t err = s->init();
        if (err != GOV_OK) {
            GLOGE(TAG, "[%s] init falhou: 0x%x", s->code, (unsigned)err);
            return false;
        }
    }
    lock();
    slot.active     = true;
    slot.count      = 0;
    slot.sampled_us = 0;
    slot.next_us    = now_us;
    unlock();
    return true;
}

static void deactivate(Slot& slot) {
    lock();
    slot.active     = false;
    slot.count      = 0;
    slot.sampled_us = 0;
    unlock();
}

bool gov_sensors_rescan(int64_t now_us) {
    bool changed = false;
    for (int i = 0; i < s_count; i++) {
        Slot& slot = s_slots[i];
        if (!slot.sensor->hotplug) continue;

        bool present = slot.sensor->probe();
        if (present && !slot.active && activate(slot, now_us)) {
            GLOGI(TAG, "[%s] conectado", slot.sensor->code);
            changed = true;
        } else if (!present && slot.active) {
            deactivate(slot);
            GLOGW(TAG, "[%s] desconectado", slot.sensor->code);
            changed = true;
        }
    }
    if (changed) rebuild_csv();
    return changed;
}

static void sampler_task(void*) {
    while (true) {
        int64_t now = gov::now_us();
        gov_sensors_sample_due(now);
        if (now >= s_next_rescan_us) {
            gov_sensors_rescan(now);
            s_next_rescan_us = now + HOTPLUG_PERIOD_US;
        }
        gov::sleep_ms(SAMPLER_TICK_MS);
    }
}

gov_err_t gov_sensor_register(const gov_sensor_t* sensor) {
    return gov_sensor_register_flags(sensor, 0);
}

gov_err_t gov_sensor_register_flags(const gov_sensor_t* sensor, uint32_t flags) {
    if (sensor == nullptr || sensor->probe == nullptr || !valid_code(sensor->code)) {
        GLOGE(TAG, "Sensor invalido: code [%s] (use [a-z0-9_]{1,24}) ou sem probe",
                 sensor && sensor->code ? sensor->code : "null");
        return GOV_ERR_INVALID_ARG;
    }
    if (find(sensor->code) != nullptr) {
        GLOGE(TAG, "Sensor [%s] registrado duas vezes", sensor->code);
        return GOV_ERR_INVALID_STATE;
    }
    if (s_count >= GOV_SENSOR_MAX) {
        GLOGE(TAG, "Limite de %d sensores atingido, [%s] ignorado", GOV_SENSOR_MAX, sensor->code);
        return GOV_ERR_NO_MEM;
    }

    if (sensor->info == nullptr && !(flags & GOV_SENSOR_DERIVED)) {
        GLOGW(TAG, "[%s] sem info: a plataforma nao vai listar pinos e metricas", sensor->code);
    }

    s_slots[s_count] = {};
    s_slots[s_count].sensor = sensor;
    s_slots[s_count].flags  = flags;
    s_count++;
    return GOV_OK;
}

int gov_sensor_count(void) {
    return s_count;
}

const char* gov_sensors_discover(void) {
    // runs once per boot; later changes come from gov_sensors_rescan()
    if (s_discovered) return s_csv;
    s_discovered = true;

    int64_t now = gov::now_us();
    bool needs_sampler = false;

    for (int i = 0; i < s_count; i++) {
        Slot& slot = s_slots[i];
        const gov_sensor_t* s = slot.sensor;

        bool present = s->probe() && activate(slot, now);
        GLOGI(TAG, "[%s] %s", s->code, present ? "detectado" : "ausente");
        if (s->hotplug || (present && s->sample_period_ms > 0)) needs_sampler = true;
    }
    rebuild_csv();

    if (needs_sampler && !s_sampler) {
        s_sampler = true;
        s_next_rescan_us = now + HOTPLUG_PERIOD_US;
        gov::start_thread("gov_sensors", 4096, 2, sampler_task, nullptr);
    }
    return s_csv;
}

void gov_sensors_active_csv(char* out, size_t len) {
    if (out == nullptr || len == 0) return;
    if (s_count == 0) { out[0] = '\0'; return; }
    lock();
    snprintf(out, len, "%s", s_csv);
    unlock();
}

int gov_sensors_collect(sensor_reading_t* out, int max) {
    int n = 0;
    int64_t now = gov::now_us();

    for (int i = 0; i < s_count && n < max; i++) {
        Slot& slot = s_slots[i];
        if (slot.flags & GOV_SENSOR_NO_TELEMETRY) continue;
        bool on_demand = slot.sensor->sample_period_ms == 0;
        // the sampler thread may be updating the slot
        lock();
        bool skip = !slot.active || (!on_demand && is_stale(slot, now));
        unlock();
        if (skip) continue;
        if (on_demand) sample(slot, now);

        lock();
        for (int r = 0; r < slot.count && n < max; r++) {
            snprintf(out[n].key, sizeof(out[n].key), "%s", slot.readings[r].metric);
            out[n].value = slot.readings[r].value;
            n++;
        }
        unlock();
    }
    return n;
}

bool gov_sensor_is_active(const char* code) {
    Slot* slot = find(code);
    if (slot == nullptr) return false;
    lock();
    bool active = slot->active;
    unlock();
    return active;
}

bool gov_sensor_get(const char* code, const char* metric, float* value, int64_t* age_ms) {
    Slot* slot = find(code);
    if (slot == nullptr) return false;

    bool found = false;
    lock();
    if (slot->active && slot->sampled_us != 0) {
        for (int r = 0; r < slot->count; r++) {
            if (strcmp(slot->readings[r].metric, metric) != 0) continue;
            if (value) *value = slot->readings[r].value;
            if (age_ms) *age_ms = (gov::now_us() - slot->sampled_us) / 1000;
            found = true;
            break;
        }
    }
    unlock();
    return found;
}
