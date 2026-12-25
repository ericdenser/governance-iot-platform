// Unit tests of the portable core pieces that need no running core: ./test_units <scenario>
// (sensor kernel and the RAM telemetry ring; moved from the old governance_core host tests)

#include <stdio.h>
#include <string.h>
#include <atomic>
#include <map>
#include <string>
#include <thread>

#include "AppState.h"
#include "AuthManager.h"
#include "gov_sensor.h"
#include "SlotRing.h"
#include "gov_rt.h"
#include "gov_port_posix.h"
#include "gov_identity.h"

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

namespace identity {

typedef std::map<std::string, std::string> Store;
static Store main_kv, copy_kv;
static bool  main_ok, has_copy, copy_ok;
static int   resets, copy_writes;
static int   writes_left;                       // power cut: writes still done before everything fails, -1 = never

static bool power()       { if (writes_left == 0) return false; if (writes_left > 0) writes_left--; return true; }
static bool open_main()   { return main_ok; }
static bool reset_main()  { if (!power()) return false; main_kv.clear(); main_ok = true; resets++; return true; }
static bool read(Store& kv, const std::string& key, char* out, size_t len) {
    auto it = kv.find(key);
    if (it == kv.end() || it->second.size() >= len) return false;
    snprintf(out, len, "%s", it->second.c_str());
    return true;
}
static bool main_get(const char* ns, const char* key, char* out, size_t len) {
    return main_ok && read(main_kv, std::string(ns) + "/" + key, out, len);
}
static bool main_set(const char* ns, const char* key, const char* v) {
    if (!main_ok || !power()) return false;
    main_kv[std::string(ns) + "/" + key] = v;
    return true;
}
static bool open_copy(bool may_erase) {
    if (!has_copy) return false;
    if (!copy_ok && may_erase) { copy_kv.clear(); copy_ok = true; }
    return copy_ok;
}
static bool copy_get(const char* key, char* out, size_t len) { return copy_ok && read(copy_kv, key, out, len); }
static bool copy_set(const char* key, const char* v) {
    if (!copy_ok || !power()) return false;
    copy_kv[key] = v;
    copy_writes++;
    return true;
}
static const gov_identity_io_t io = { open_main, reset_main, main_get, main_set, open_copy, copy_get, copy_set };

static void provisioned(const char* device = "dev-1") {
    main_kv = { {"crypto_store/device_id", device}, {"crypto_store/client_id", device}, {"crypto_store/client_secret", "s3cr3t"},
                {"crypto_store/wifi_ssid", "lab"}, {"crypto_store/wifi_pass", "secret12"},
                {"crypto_store/plat_mqtt", "mqtt://broker:1883"}, {"crypto_store/plat_kc", "http://kc:8080"},
                {"crypto_store/plat_realm", "IOT-REALM"}, {"main_store/fw_version", "1.0"}, {"main_store/fw_sha", "sha-1.0"} };
    main_ok = true;
}
static void fresh_board() {
    copy_kv.clear();
    has_copy = copy_ok = true;
    resets = copy_writes = 0;
    writes_left = -1;
    provisioned();
}

static void copy_and_restore() {
    // copied once, not rewritten while nothing changes
    fresh_board();
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_MAIN);
    CHECK(gov_identity_sync(&io));
    int writes = copy_writes;
    CHECK(writes > 0 && gov_identity_sync(&io) && copy_writes == writes);
    main_kv["crypto_store/wifi2_ssid"] = "spare";
    CHECK(gov_identity_sync(&io) && copy_writes > writes);

    // main store unreadable: erased, everything back
    Store before = main_kv;
    before["crypto_store/wifi2_pass"] = "";
    main_ok = false;
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_RESTORED);
    CHECK(resets == 1);
    for (auto& kv : before) CHECK(main_kv[kv.first] == kv.second);
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_MAIN);

    // opens empty (someone erased it): back too, without erasing again
    main_kv.clear();
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_RESTORED && resets == 1);
    CHECK(main_kv["crypto_store/client_secret"] == "s3cr3t" && main_kv["main_store/fw_version"] == "1.0");

    // lost only the credentials
    main_kv.erase("crypto_store/client_secret");
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_RESTORED);
    CHECK(main_kv["crypto_store/client_secret"] == "s3cr3t");
}

static void never_erases_without_a_copy() {
    fresh_board();
    main_ok = false;                             // no copy was ever made
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_UNREADABLE && resets == 0);
    has_copy = false;                            // board without the partition
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_UNREADABLE && resets == 0);
    main_ok = true;
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_MAIN && !gov_identity_sync(&io));
    main_kv.clear();
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_MISSING);

    // both unreadable (an image with another NVS version): neither is touched, the older image still reads them
    fresh_board();
    CHECK(gov_identity_sync(&io));
    main_ok = copy_ok = false;
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_UNREADABLE && resets == 0 && !copy_kv.empty());

    // unreadable copy with a good main store: made again
    main_ok = true;
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_MAIN && gov_identity_sync(&io));
    main_ok = false;
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_RESTORED);

    // damaged copy: not trusted
    fresh_board();
    CHECK(gov_identity_sync(&io));
    copy_kv["client_secret"] = "s3cr3x";
    main_ok = false;
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_UNREADABLE && resets == 0);
}

// A new install package always wins: the old identity can never come back
static void new_package_replaces_the_copy() {
    fresh_board();
    CHECK(gov_identity_sync(&io));
    main_kv = { {"crypto_store/device_id", "dev-2"}, {"crypto_store/prov_token", "tok"}, {"crypto_store/wifi_ssid", "lab"} };
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_MAIN);
    CHECK(!gov_identity_sync(&io));              // not activated yet: nothing to copy
    main_ok = false;
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_UNREADABLE && resets == 0);

    fresh_board();
    CHECK(gov_identity_sync(&io));
    provisioned("dev-2");                        // activated, the copy still has the old one
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_MAIN && gov_identity_sync(&io));
    main_kv.clear();
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_RESTORED && main_kv["crypto_store/device_id"] == "dev-2");

    // the main store has another identity with something missing: never mixed with the copy
    main_kv = { {"crypto_store/device_id", "dev-3"} };
    CHECK(gov_identity_open(&io) == GOV_IDENTITY_MISSING && main_kv["crypto_store/device_id"] == "dev-3");
}

// Power lost at every single write, while copying and while restoring
static void power_cuts() {
    for (int cut = 0; cut < 40; cut++) {
        fresh_board();
        CHECK(gov_identity_sync(&io));
        main_kv["crypto_store/wifi_ssid"] = "other";
        writes_left = cut;
        gov_identity_sync(&io);
        writes_left = -1;
        main_ok = false;
        gov_identity_result_t r = gov_identity_open(&io);
        // never a mix that claims to be good: either a whole copy or none
        if (r == GOV_IDENTITY_RESTORED) CHECK(main_kv["crypto_store/device_id"] == "dev-1" && !main_kv["crypto_store/wifi_ssid"].empty());
        else                            CHECK(r == GOV_IDENTITY_UNREADABLE && resets == 0);

        fresh_board();
        CHECK(gov_identity_sync(&io));
        Store whole = main_kv;
        main_ok = false;
        writes_left = cut;
        gov_identity_open(&io);
        writes_left = -1;
        gov_identity_result_t again = gov_identity_open(&io);
        CHECK(again == GOV_IDENTITY_RESTORED || again == GOV_IDENTITY_MAIN);
        for (auto& kv : whole) CHECK(main_kv[kv.first] == kv.second);
    }
}

static void platform_address() {
    gov_platform_t p;
    fresh_board();
    CHECK(gov_platform_load(main_get, false, &p) && strcmp(p.mqtt_uri, "mqtt://broker:1883") == 0);
    CHECK(strcmp(p.keycloak_url, "http://kc:8080") == 0 && strcmp(p.realm, "IOT-REALM") == 0);
    CHECK(!gov_platform_load(main_get, true, &p));
    main_kv.erase("crypto_store/plat_kc");       // incomplete: the compiled address is used
    CHECK(!gov_platform_load(main_get, false, &p));
    main_kv["crypto_store/plat_kc"] = "";
    CHECK(!gov_platform_load(main_get, false, &p));
}

static void identity_copy() {
    copy_and_restore();
    never_erases_without_a_copy();
    new_package_replaces_the_copy();
    power_cuts();
    platform_address();
}
}  // namespace identity

// What the core threads share, used from two threads at once; SAN=thread also reports what no check sees
namespace threads {
static void bind_real_port() {
    static gov_config_t cfg;
    gov_config_defaults(&cfg);
    cfg.keycloak_url = "http://kc:8080";
    gov::bind(posix_port::get(), &cfg);
    AppState::init();
}

// The broker refuses the old token (event thread) while the worker gets a new one
static void token() {
    posix_port::kv_set("crypto_store", "client_id", "dev-1");
    posix_port::kv_set("crypto_store", "client_secret", "secret");
    bind_real_port();
    std::atomic<bool> done{false};
    std::thread events([&] { while (!done) AuthManager::invalidateCache(); });
    int empty = 0, broken = 0;
    for (int i = 0; i < 5000; i++) {
        std::string jwt = AuthManager::getJwt();
        if (jwt.empty()) empty++;
        else if (jwt.rfind("jwt-", 0) != 0) broken++;
    }
    done = true;
    events.join();
    printf("    empty: %d, broken: %d\n", empty, broken);
    CHECK(empty == 0);
    CHECK(broken == 0);
}

// Two threads report errors at once: what is stored for the next boot matches what is active
static void stored_errors() {
    bind_real_port();
    int wrong = 0;
    for (int i = 0; i < 1500; i++) {
        std::atomic<int> ready{0};
        auto flip = [&](ErrorCode code) {
            ready++;
            while (ready < 2) {}
            if (i % 2) AppState::resolveError(code);
            else       AppState::setError(code, "x", {"test", "flip"});
        };
        std::thread a(flip, ErrorCode::OTA_FAIL), b(flip, ErrorCode::WIFI_TIMEOUT);
        a.join();
        b.join();
        long stored = atol(posix_port::kv_get("error_store", "active_mask").c_str());
        long active = (AppState::isErrorActive(ErrorCode::OTA_FAIL)     ? 1L << (int)ErrorCode::OTA_FAIL     : 0) |
                      (AppState::isErrorActive(ErrorCode::WIFI_TIMEOUT) ? 1L << (int)ErrorCode::WIFI_TIMEOUT : 0);
        if (stored != active) wrong++;
        while (AppState::hasQueuedErrors()) AppState::popError();
    }
    printf("    stored differs from active: %d of 1500\n", wrong);
    CHECK(wrong == 0);
}

static std::atomic<bool> plugged{true};
static bool probe_yes(void)  { return true; }
static bool probe_plug(void) { return plugged; }
static int  read_one(gov_reading_t* out, int) { out[0] = { "level", 7.0f }; return 1; }
static const gov_sensor_t fixed   = { "fixed_s", 1, probe_yes,  nullptr, read_one };
static const gov_sensor_t movable = { "plug_s",  1, probe_plug, nullptr, read_one, nullptr, true };

// The sampler plugs, unplugs and samples while telemetry and status read
static void sensors() {
    bind_test_port();
    g_fake_now_us = 1000000;
    CHECK(gov_sensor_register(&fixed) == GOV_OK);
    CHECK(gov_sensor_register(&movable) == GOV_OK);
    gov_sensors_discover();
    std::atomic<bool> done{false};
    std::thread sampler([&] {
        for (int i = 0; i < 3000; i++) {
            plugged = i % 3 != 0;
            gov_sensors_rescan(1000000);
            gov_sensors_sample_due(1000000 + i);
        }
        done = true;
    });
    while (!done) {
        sensor_reading_t out[8];
        char csv[64];
        float v = 7.0f;
        int n = gov_sensors_collect(out, 8);
        for (int i = 0; i < n; i++) CHECK(out[i].value == 7.0f);
        gov_sensors_active_csv(csv, sizeof(csv));
        if (gov_sensor_is_active("plug_s")) gov_sensor_get("plug_s", "level", &v, nullptr);
        CHECK(v == 7.0f);
    }
    sampler.join();
}
}  // namespace threads

int main(int argc, char** argv) {
    std::string name = argc > 1 ? argv[1] : "";
    printf("%s\n", name.c_str());
    if      (name == "sensor_kernel") { bind_test_port(); kernel::sensor_kernel(); }
    else if (name == "sensor_flags")  { bind_test_port(); flags::sensor_flags(); }
    else if (name == "slot_ring")     ring::slot_ring();
    else if (name == "identity_copy") identity::identity_copy();
    else if (name == "threads_token")         threads::token();
    else if (name == "threads_stored_errors") threads::stored_errors();
    else if (name == "threads_sensors")       threads::sensors();
    else { printf("unknown scenario\n"); return 2; }
    printf("  %s (%d failure(s))\n", failures ? "FAIL" : "ok  ", failures);
    return failures ? 1 : 0;
}
