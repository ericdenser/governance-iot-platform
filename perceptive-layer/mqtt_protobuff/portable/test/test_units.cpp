// Unit tests of the portable core pieces that need no running core: ./test_units <scenario>
// (sensor kernel and the RAM telemetry ring; moved from the old governance_core host tests)

#include <stdio.h>
#include <string.h>
#include <string>

#include "gov_sensor.h"
#include "SlotRing.h"
#include "gov_rt.h"
#include "gov_port_posix.h"

static int failures = 0;
#define CHECK(cond) do { if (!(cond)) { printf("FAIL %s:%d  %s\n", __FILE__, __LINE__, #cond); failures++; } } while (0)

// The kernel reads the clock and starts its sampler through the port: a fake clock, threads only counted
static int64_t g_fake_now_us = 0;
static int     g_tasks_created = 0;

static int64_t fake_now_us() { return g_fake_now_us; }
static bool    count_thread(const char*, uint32_t, int, void (*)(void*), void*) { g_tasks_created++; return true; }

static void bind_test_port() {
    static gov_port_t port;
    static gov_config_t cfg;
    port = *posix_port::get();
    port.now_us = fake_now_us;
    port.thread_start = count_thread;
    gov_config_defaults(&cfg);
    gov::bind(&port, &cfg);
}

namespace kernel {
static int reads_a = 0, inits_a = 0;
static bool probe_yes(void) { return true; }
static bool probe_no(void) { return false; }
static gov_err_t init_a(void) { inits_a++; return GOV_OK; }
static gov_err_t init_fail(void) { return GOV_FAIL; }
static int read_a(gov_reading_t* out, int) {
    reads_a++;
    out[0] = { "temperature", 21.5f };
    out[1] = { "pressure", 1013.0f };
    return 2;
}
static int read_now(gov_reading_t* out, int) { out[0] = { "level", 7.0f }; return 1; }

static const gov_sensor_t sensor_a      = { "fake_a", 1000, probe_yes, init_a, read_a };
static const gov_sensor_t sensor_absent = { "fake_b", 1000, probe_no, nullptr, read_a };
static const gov_sensor_t sensor_broken = { "fake_c", 1000, probe_yes, init_fail, read_a };
static const gov_sensor_t sensor_now    = { "fake_d", 0, probe_yes, nullptr, read_now };
static const gov_sensor_t sensor_flag   = { "fake_e", 0, probe_yes, nullptr, nullptr };
static const gov_sensor_t bad_code      = { "Fake-X", 0, probe_yes, nullptr, nullptr };
static const gov_sensor_t no_probe      = { "fake_f", 0, nullptr, nullptr, nullptr };

static bool plugged = false;
static int  inits_hp = 0;
static bool probe_plug(void) { return plugged; }
static gov_err_t init_hp(void) { inits_hp++; return GOV_OK; }
static int read_hp(gov_reading_t* out, int) { out[0] = { "co2_ppm", 450.0f }; return 1; }
static const gov_sensor_t sensor_hp     = { "fake_hp", 1000, probe_plug, init_hp, read_hp, nullptr, true };
// not hotplug: stays as detected at boot even if it disappears
static const gov_sensor_t sensor_fixed  = { "fake_fixed", 0, probe_plug, nullptr, nullptr, nullptr, false };

void sensor_kernel() {
    // registration rules
    CHECK(gov_sensor_register(&bad_code) == GOV_ERR_INVALID_ARG);
    CHECK(gov_sensor_register(&no_probe) == GOV_ERR_INVALID_ARG);
    CHECK(gov_sensor_register(&sensor_a) == GOV_OK);
    CHECK(gov_sensor_register(&sensor_a) == GOV_ERR_INVALID_STATE);
    CHECK(gov_sensor_register(&sensor_absent) == GOV_OK);
    CHECK(gov_sensor_register(&sensor_broken) == GOV_OK);
    CHECK(gov_sensor_register(&sensor_now) == GOV_OK);
    CHECK(gov_sensor_register(&sensor_flag) == GOV_OK);
    CHECK(gov_sensor_register(&sensor_hp) == GOV_OK);
    CHECK(gov_sensor_register(&sensor_fixed) == GOV_OK);
    CHECK(gov_sensor_count() == 7);

    // discovery: absent and failed-init sensors are left out, init runs once
    const char* csv = gov_sensors_discover();
    CHECK(strcmp(csv, "fake_a,fake_d,fake_e") == 0);
    CHECK(inits_hp == 0);
    CHECK(inits_a == 1);
    CHECK(g_tasks_created == 1);
    gov_sensors_discover();
    CHECK(inits_a == 1);
    CHECK(gov_sensor_is_active("fake_a"));
    CHECK(!gov_sensor_is_active("fake_b"));
    CHECK(!gov_sensor_is_active("fake_c"));

    // nothing sampled yet: periodic sensor is skipped, period 0 is read on collect
    sensor_reading_t out[16] = {};
    int n = gov_sensors_collect(out, 16);
    CHECK(n == 1 && strcmp(out[0].key, "level") == 0 && out[0].value == 7.0f);

    // sampler runs the due sensor, then waits for its period
    g_fake_now_us = 1000;
    gov_sensors_sample_due(g_fake_now_us);
    CHECK(reads_a == 1);
    g_fake_now_us = 500000;
    gov_sensors_sample_due(g_fake_now_us);
    CHECK(reads_a == 1);
    g_fake_now_us = 1001000;
    gov_sensors_sample_due(g_fake_now_us);
    CHECK(reads_a == 2);

    memset(out, 0, sizeof(out));
    n = gov_sensors_collect(out, 16);
    CHECK(n == 3);
    CHECK(strcmp(out[0].key, "temperature") == 0 && out[0].value == 21.5f);
    CHECK(strcmp(out[1].key, "pressure") == 0);
    CHECK(strcmp(out[2].key, "level") == 0);

    // max is respected
    memset(out, 0, sizeof(out));
    CHECK(gov_sensors_collect(out, 2) == 2);

    // cached value lookup
    float v = 0; int64_t age = -1;
    g_fake_now_us = 1201000;
    CHECK(gov_sensor_get("fake_a", "pressure", &v, &age) && v == 1013.0f && age == 200);
    CHECK(!gov_sensor_get("fake_a", "humidity", &v, &age));
    CHECK(!gov_sensor_get("fake_b", "temperature", &v, &age));

    // stale cache (more than 3 periods without sampling) is not sent
    g_fake_now_us = 1001000 + 3000001;
    memset(out, 0, sizeof(out));
    n = gov_sensors_collect(out, 16);
    CHECK(n == 1 && strcmp(out[0].key, "level") == 0);

    // hot-plug: plugged after boot -> init runs and it joins the list
    char list[400];
    plugged = true;
    CHECK(gov_sensors_rescan(5000000));
    CHECK(inits_hp == 1);
    gov_sensors_active_csv(list, sizeof(list));
    CHECK(strcmp(list, "fake_a,fake_d,fake_e,fake_hp") == 0);
    CHECK(!gov_sensor_is_active("fake_fixed"));
    CHECK(!gov_sensors_rescan(5100000));

    g_fake_now_us = 5000000;
    gov_sensors_sample_due(g_fake_now_us);
    CHECK(gov_sensor_get("fake_hp", "co2_ppm", &v, &age) && v == 450.0f);

    // unplugged -> leaves the list and its cache is dropped
    plugged = false;
    CHECK(gov_sensors_rescan(6000000));
    gov_sensors_active_csv(list, sizeof(list));
    CHECK(strcmp(list, "fake_a,fake_d,fake_e") == 0);
    CHECK(!gov_sensor_get("fake_hp", "co2_ppm", &v, &age));

    // plugged again -> init runs again (reconfigures the chip)
    plugged = true;
    CHECK(gov_sensors_rescan(7000000));
    CHECK(inits_hp == 2);
    CHECK(!gov_sensor_get("fake_hp", "co2_ppm", &v, &age));

}
}  // namespace kernel

namespace flags {
static bool probe_yes(void) { return true; }
static int read_raw(gov_reading_t* out, int) { out[0] = { "temperature", 25.0f }; return 1; }
static int read_fused(gov_reading_t* out, int) {
    float t = 0;
    if (!gov_sensor_get("raw_t", "temperature", &t, nullptr)) return 0;
    out[0] = { "temperature", t + 1.0f };
    return 1;
}
static int read_norm(gov_reading_t* out, int) { out[0] = { "rssi_x", 3.0f }; return 1; }

static const gov_sensor_t raw     = { "raw_t", 1000, probe_yes, nullptr, read_raw };
static const gov_sensor_t normal  = { "normal", 1000, probe_yes, nullptr, read_norm };
static const gov_sensor_t derived = { "fused", 1000, probe_yes, nullptr, read_fused };

void sensor_flags() {
    CHECK(gov_sensor_register_flags(&raw, GOV_SENSOR_NO_TELEMETRY) == GOV_OK);
    CHECK(gov_sensor_register(&normal) == GOV_OK);
    CHECK(gov_sensor_register_flags(&derived, GOV_SENSOR_DERIVED) == GOV_OK);

    // derived is not hardware: left out of the reported list
    CHECK(strcmp(gov_sensors_discover(), "raw_t,normal") == 0);

    // registration order: raw is sampled before the derived one reads it
    g_fake_now_us = 1000;
    gov_sensors_sample_due(g_fake_now_us);

    sensor_reading_t out[16] = {};
    int n = gov_sensors_collect(out, 16);
    CHECK(n == 2);
    CHECK(strcmp(out[0].key, "rssi_x") == 0);
    CHECK(strcmp(out[1].key, "temperature") == 0 && out[1].value == 26.0f);

    // raw value still available to other code (UI, fusion)
    float v = 0;
    CHECK(gov_sensor_get("raw_t", "temperature", &v, nullptr) && v == 25.0f);

}
}  // namespace flags

namespace ring {
typedef SlotRing<8> Ring;

static void push_str(Ring& r, const char* s) { r.push((const uint8_t*)s, strlen(s)); }

static bool peek_str(Ring& r, char* out, uint32_t* seq) {
    size_t len = 0;
    if (!r.peek((uint8_t*)out, &len, seq)) return false;
    out[len] = '\0';
    return true;
}

void slot_ring() {
    Ring::Slot storage[3];
    Ring r;
    char buf[16];
    uint32_t seq = 0;

    // no storage yet
    CHECK(!r.push((const uint8_t*)"a", 1));
    r.attach(storage, 3);

    // oldest first
    push_str(r, "t1"); push_str(r, "t2");
    CHECK(r.count() == 2);
    CHECK(peek_str(r, buf, &seq) && strcmp(buf, "t1") == 0);
    r.pop(seq);
    CHECK(peek_str(r, buf, &seq) && strcmp(buf, "t2") == 0);
    r.pop(seq);
    CHECK(r.count() == 0 && !peek_str(r, buf, &seq));

    // full: overwrites the oldest and counts it
    push_str(r, "a"); push_str(r, "b"); push_str(r, "c"); push_str(r, "d");
    CHECK(r.count() == 3 && r.dropped() == 1);
    CHECK(peek_str(r, buf, &seq) && strcmp(buf, "b") == 0);

    // the peeked record gets overwritten before pop: pop must not drop the next one
    push_str(r, "e");
    r.pop(seq);
    CHECK(r.count() == 3);
    CHECK(peek_str(r, buf, &seq) && strcmp(buf, "c") == 0);

    // record bigger than a slot is refused
    CHECK(!r.push((const uint8_t*)"123456789", 9));
    CHECK(r.count() == 3);

}
}  // namespace ring

int main(int argc, char** argv) {
    std::string name = argc > 1 ? argv[1] : "";
    printf("%s\n", name.c_str());
    if      (name == "sensor_kernel") { bind_test_port(); kernel::sensor_kernel(); }
    else if (name == "sensor_flags")  { bind_test_port(); flags::sensor_flags(); }
    else if (name == "slot_ring")     ring::slot_ring();
    else { printf("unknown scenario\n"); return 2; }
    printf("  %s (%d failure(s))\n", failures ? "FAIL" : "ok  ", failures);
    return failures ? 1 : 0;
}
