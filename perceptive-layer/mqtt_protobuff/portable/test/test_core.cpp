// Runs the core on the PC port, one scenario per process: ./test_core <scenario>

#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>
#include <string>
#include <vector>
#include <unistd.h>
#if defined(__SANITIZE_ADDRESS__)
#include <sanitizer/lsan_interface.h>
#endif

#include "governance_core.h"
#include "gov_port_posix.h"
#include "FlashRing.h"

using namespace posix_port;

static int s_failed = 0;

#define CHECK(cond, what) do { \
    if (cond) { printf("  ok   %s\n", what); } \
    else      { printf("  FAIL %s\n", what); s_failed++; } \
} while (0)

static gov_config_t s_cfg;

static int read_telemetry(sensor_reading_t* out, int max) {
    if (max < 1) return 0;
    snprintf(out[0].key, sizeof(out[0].key), "temp_c");
    out[0].value = 21.5f;
    return 1;
}

static bool s_app_readings = true;
static bool s_hang_boot = false;

static void hang_display(int, int) { for (;;) usleep(100000); }

static void* core_thread(void*) {
    governance_hooks_t hooks = {};
    if (s_app_readings) hooks.read_telemetry = read_telemetry;
    if (s_hang_boot) hooks.display_lcd = hang_display;
    governance_core_run(posix_port::get(), &s_cfg, &hooks);
    return nullptr;
}

static void provision() {
    kv_set("crypto_store", "device_id", "dev-1");
    kv_set("crypto_store", "wifi_ssid", "lab");
    kv_set("crypto_store", "wifi_pass", "secret");
    kv_set("crypto_store", "client_id", "dev-1");
    kv_set("crypto_store", "client_secret", "s3cr3t");
    kv_set("main_store", "fw_version", "1.0");
    kv_set("main_store", "fw_sha", "sha-1.0");
}

static void start_core(uint32_t boot_timeout_s = 3600) {
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri       = "mqtt://broker:1883";
    s_cfg.keycloak_url          = "http://kc:8080";
    s_cfg.telemetry_interval_ms = 200;
    s_cfg.status_interval_ms    = 200;
    s_cfg.boot_timeout_s        = boot_timeout_s;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
}

static bool published_on(const char* topic_prefix) {
    SimLock lock;
    for (const auto& p : sim().published) if (p.topic.rfind(topic_prefix, 0) == 0) return true;
    return false;
}

static bool published_containing(const char* topic_prefix, const char* text) {
    SimLock lock;
    for (const auto& p : sim().published)
        if (p.topic.rfind(topic_prefix, 0) == 0 && p.data.find(text) != std::string::npos) return true;
    return false;
}

static bool        connected_to(const char* ssid) { SimLock lock; return sim().connected_ssid == ssid; }
static std::string first_ssid_tried()             { SimLock lock; return sim().net_ssids_tried.empty() ? "" : sim().net_ssids_tried.front(); }
static size_t      ssids_tried()                  { SimLock lock; return sim().net_ssids_tried.size(); }
static size_t      published_count()              { SimLock lock; return sim().published.size(); }

static bool logged(const char* text) {
    SimLock lock;
    for (const auto& l : sim().log) if (l.find(text) != std::string::npos) return true;
    return false;
}

static const char* UPDATE_CMD =
    "{\"command\":\"UPDATE\",\"payload\":{\"version\":\"2.0\",\"url\":\"http://files/fw.bin\",\"versionSHA\":\"sha-2.0\"}}";

static bool wait_operational() {
    return wait_for([] { return published_on("telemetry/dev-1") && published_on("status/dev-1"); }, 8000);
}

// Hardware with every optional feature
static void scenario_full() {
    provision();
    start_core();
    CHECK(wait_operational(), "boots, connects and publishes status and telemetry");
    CHECK(wait_for([] { return !sim().subscriptions.empty() && sim().subscriptions[0] == "commands/dev-1/#"; }, 1000),
          "subscribes to its command topic");
    CHECK(published_containing("telemetry/dev-1", "temp_c"), "telemetry carries the app reading");

    broker_send("commands/dev-1/update", UPDATE_CMD);
    CHECK(wait_for([] { return sim().ota_downloaded_url == "http://files/fw.bin"; }, 3000), "UPDATE downloads through the port");
    CHECK(wait_for([] { return sim().restarts == 1; }, 4000), "restarts after the update");
    CHECK(kv_get("main_store", "fw_version") == "2.0" && kv_get("ota_store", "prev_ver") == "1.0",
          "stores the new version and keeps the previous one for rollback");
}

// Board with only the required entries plus HTTP (needed for the token)
static void scenario_minimal() {
    sim().has_ota = sim().has_deep_sleep = sim().has_wdt = sim().has_clock = sim().has_ntp = sim().has_reset_reason = false;
    provision();
    start_core();
    CHECK(wait_operational(), "works without OTA, deep sleep, watchdog, clock, NTP and reset reason");

    broker_send("commands/dev-1/update", UPDATE_CMD);
    CHECK(wait_for([] { return published_containing("error/dev-1", "UPDATE nao suportado"); }, 8000),
          "UPDATE is refused and reported");
    broker_send("commands/dev-1/sleep", "{\"command\":\"DEEP_SLEEP\",\"payload\":{\"duration_s\":60}}");
    CHECK(wait_for([] { return published_containing("error/dev-1", "DEEP_SLEEP nao suportado"); }, 8000),
          "DEEP_SLEEP is refused and reported");
    CHECK(sim().restarts == 0 && sim().deep_sleep_s == -1, "nothing restarted or slept");
    CHECK(wait_for([] { return sim().published.size() > 6; }, 3000), "keeps publishing after the refused commands");

    broker_send("commands/dev-1/reboot", "{\"command\":\"REBOOT\",\"payload\":{}}");
    CHECK(wait_for([] { return sim().restarts == 1; }, 7000), "REBOOT still works");
}

static void scenario_nohttp() {
    sim().has_http = false;
    provision();
    start_core();
    CHECK(wait_for([] { return logged("Sem HTTP nao ha como obter o token"); }, 2000), "warns that the token cannot be fetched");
    CHECK(!wait_for([] { return !sim().published.empty(); }, 2000), "never publishes without a token");
}

static int telemetry_count(const char* text) {
    SimLock lock;
    for (const auto& p : sim().published) {
        if (p.topic.rfind("telemetry/dev-1", 0) != 0) continue;
        int count = 0;
        for (size_t at = p.data.find(text); at != std::string::npos; at = p.data.find(text, at + 1)) count++;
        return count;
    }
    return -1;
}

// No sensor plugin and no app: the core still reports what the hardware itself measures
static void scenario_platform() {
    s_app_readings = false;
    sim().has_temp = true;
    provision();
    start_core();
    CHECK(wait_for([] { return published_on("telemetry/dev-1"); }, 8000), "publishes telemetry without plugins or app");
    CHECK(published_containing("telemetry/dev-1", "temp_c"), "telemetry carries the chip temperature");
    CHECK(published_containing("telemetry/dev-1", "rssi"), "telemetry carries the link rssi");
}

// Hardware without a temperature sensor, and an app that already sends temp_c
static void scenario_platform_overlap() {
    provision();
    start_core();
    CHECK(wait_for([] { return published_on("telemetry/dev-1"); }, 8000), "publishes telemetry");
    CHECK(published_containing("telemetry/dev-1", "rssi"), "rssi is reported");
    CHECK(telemetry_count("temp_c") == 1, "no sensor on the chip: only the app temp_c");
}

static void scenario_platform_dedupe() {
    sim().has_temp = true;
    provision();
    start_core();
    CHECK(wait_for([] { return published_on("telemetry/dev-1"); }, 8000), "publishes telemetry");
    CHECK(telemetry_count("temp_c") == 1, "the app temp_c wins over the chip one, never twice");
}

static void* cycle_thread(void*) {
    governance_hooks_t hooks = {};
    hooks.read_telemetry = read_telemetry;
    governance_core_run(posix_port::get(), &s_cfg, &hooks);
    return nullptr;
}

static void scenario_cycle() {
    provision();
    gov_config_defaults(&s_cfg);
    s_cfg.telemetry_interval_ms      = 200;
    s_cfg.status_interval_ms         = 200;
    s_cfg.boot_timeout_s             = 3600;
    s_cfg.deep_sleep_cycle           = true;
    s_cfg.deep_sleep_wake_interval_s = 777;
    pthread_t t;
    pthread_create(&t, nullptr, cycle_thread, nullptr);
    pthread_detach(t);
    CHECK(wait_for([] { return sim().deep_sleep_s == 777; }, 20000), "publishes once and sleeps for the configured interval");
    CHECK(kv_get("main_store", "hib_reason") == "DEEP_SLEEP", "records why it slept");
}

// Plugged-in device (no deep sleep): reaching OPERATIONAL cancels the boot timeout
static void scenario_boot_timeout_operational() {
    provision();
    start_core(8);   // the simulated boot takes ~5 s: a 5 s timeout left only milliseconds of margin
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(!wait_for([] { return sim().restarts > 0; }, 10000), "stays up past the boot timeout");
    CHECK(logged("boot timeout cancelado"), "logs that the boot timeout was cancelled");
}

// Boot hung before the operational tasks start: the boot timeout still restarts
static void scenario_boot_timeout_stuck() {
    s_hang_boot = true;
    provision();
    start_core(2);
    CHECK(wait_for([] { return sim().restarts == 1; }, 5000), "restarts when OPERATIONAL is never reached");
    CHECK(logged("Boot timeout"), "logs why it restarted");
}

static bool watched_and_fed(const char* name, int64_t within_us) {
    SimLock lock;
    auto it = sim().wdt_fed_us.find(name);
    return it != sim().wdt_fed_us.end() && now_us() - it->second < within_us;
}

// Every long-lived OPERATIONAL thread is watched and fed, even with a status interval longer than the watchdog
static void scenario_watched() {
    provision();
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri       = "mqtt://broker:1883";
    s_cfg.keycloak_url          = "http://kc:8080";
    s_cfg.telemetry_interval_ms = 200;
    s_cfg.status_interval_ms    = 120000;
    s_cfg.boot_timeout_s        = 3600;
    s_cfg.telemetry_buffer      = true;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
    CHECK(wait_operational(), "reaches OPERATIONAL");
    usleep(3000000);
    for (const char* name : {"telemetry", "status", "mqtt_pub", "tele_send", "mqtt_worker"}) {
        std::string what = std::string(name) + " is watched and fed within 2 s";
        CHECK(watched_and_fed(name, 2000000), what.c_str());
    }
}

static size_t telemetry_published() {
    SimLock lock;
    size_t n = 0;
    for (const auto& p : sim().published) if (p.topic.rfind("telemetry/", 0) == 0) n++;
    return n;
}

// Broker away for a while: readings are kept, then all of them go out once it is back, without a restart
static void scenario_buffer_outage() {
    provision();
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri       = "mqtt://broker:1883";
    s_cfg.keycloak_url          = "http://kc:8080";
    s_cfg.telemetry_interval_ms = 200;
    s_cfg.boot_timeout_s        = 3600;
    s_cfg.telemetry_buffer      = true;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
    CHECK(wait_operational(), "reaches OPERATIONAL");
    usleep(1000000);

    broker_drop();
    usleep(3000000);
    size_t before = telemetry_published();
    CHECK(logged("leitura guardada"), "keeps readings while the broker is away");

    sim().broker_up = true;
    CHECK(wait_for([before] { return telemetry_published() >= before + 14; }, 20000),
          "the ~15 readings kept during the 3 s away are published once the broker is back");
    CHECK(sim().restarts == 0, "no restart");
}

// Top-level varint field of an encoded protobuf message; 0 when absent
static uint64_t pb_field(const std::string& msg, uint32_t field) {
    size_t i = 0;
    uint64_t found = 0;
    auto varint = [&](uint64_t& v) {
        v = 0;
        for (int shift = 0; i < msg.size(); shift += 7) {
            uint8_t b = (uint8_t)msg[i++];
            v |= (uint64_t)(b & 0x7f) << shift;
            if (!(b & 0x80)) return true;
        }
        return false;
    };
    while (i < msg.size()) {
        uint64_t key, v;
        if (!varint(key)) break;
        uint32_t wt = key & 7;
        if (wt == 0)      { if (!varint(v)) break; if ((key >> 3) == field) found = v; }
        else if (wt == 2) { if (!varint(v)) break; i += v; }
        else if (wt == 5) i += 4;
        else if (wt == 1) i += 8;
        else break;
    }
    return found;
}

static int64_t host_ms() {
    struct timeval tv;
    gettimeofday(&tv, nullptr);
    return (int64_t)tv.tv_sec * 1000 + tv.tv_usec / 1000;
}

static std::vector<std::string> telemetry_from(size_t index) {
    SimLock lock;
    std::vector<std::string> out;
    size_t n = 0;
    for (const auto& p : sim().published) {
        if (p.topic.rfind("telemetry/", 0) != 0) continue;
        if (n++ >= index) out.push_back(p.data);
    }
    return out;
}

// No reading lost: consecutive telemetry times are one interval apart (a gap means dropped readings)
static bool no_gap(const std::vector<std::string>& msgs, uint64_t max_ms) {
    for (size_t k = 1; k < msgs.size(); k++) {
        uint64_t a = pb_field(msgs[k - 1], 4), b = pb_field(msgs[k], 4);
        if (!a || !b || b < a || b - a > max_ms) {
            printf("    gap between #%zu and #%zu: %lld ms\n", k - 1, k, (long long)b - (long long)a);
            return false;
        }
    }
    return true;
}

static void start_buffered() {
    provision();
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri       = "mqtt://broker:1883";
    s_cfg.keycloak_url          = "http://kc:8080";
    s_cfg.telemetry_interval_ms = 200;
    s_cfg.boot_timeout_s        = 3600;
    s_cfg.telemetry_buffer      = true;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
}

// Fields of DeviceTelemetry: 3 = timestamp (s), 4 = timestamp_ms, 5 = age_ms
// A buffered reading keeps the time it was read, not the time it was sent
static void scenario_reading_time() {
    start_buffered();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    usleep(1000000);
    int64_t dropped_at = host_ms();
    broker_drop();
    usleep(3000000);
    size_t before = telemetry_published();
    int64_t back_at = host_ms();
    sim().broker_up = true;
    CHECK(wait_for([before] { return telemetry_published() >= before + 14; }, 20000), "buffered readings are sent");

    int read_before_back = 0, with_time = 0, seconds_match = 0, with_age = 0;
    auto sent = telemetry_from(before);
    for (const std::string& m : sent) {
        uint64_t ms = pb_field(m, 4);
        if (ms) with_time++;
        if (ms && pb_field(m, 3) == ms / 1000) seconds_match++;
        if (pb_field(m, 5)) with_age++;
        if (ms && (int64_t)ms >= dropped_at - 500 && (int64_t)ms < back_at - 300) read_before_back++;
    }
    CHECK(with_time == (int)sent.size(), "every reading carries timestamp_ms");
    CHECK(seconds_match == (int)sent.size(), "timestamp (s) matches timestamp_ms for older servers");
    CHECK(read_before_back >= 10, "the time is when each reading was taken, before the broker came back");
    CHECK(with_age == 0, "no age_ms when the clock is valid");
    CHECK(no_gap(telemetry_from(0), 450), "no reading lost from boot to after the outage, in order");
}

// No clock source at boot: telemetry and status go without a time; readings taken before the clock is set
// get their real time from the uptime once it is
static void scenario_no_clock() {
    sim().clock_valid = false;
    sim().ntp_ok = false;
    start_buffered();
    CHECK(wait_operational(), "reaches OPERATIONAL without a clock");
    usleep(1500000);

    bool status_without_time = false, telemetry_without_time = false;
    { SimLock lock;
    for (const auto& p : sim().published) {
        if (p.topic.rfind("status/", 0) == 0 && pb_field(p.data, 6) == 0) status_without_time = true;
        if (p.topic.rfind("telemetry/", 0) == 0 && pb_field(p.data, 3) == 0 && pb_field(p.data, 4) == 0) telemetry_without_time = true;
    } }
    CHECK(status_without_time, "status goes without a time");
    CHECK(telemetry_without_time, "telemetry goes without a time");

    int64_t dropped_at = host_ms();
    broker_drop();
    usleep(2000000);
    int64_t clock_at = host_ms();
    sim().clock_valid = true;   // GPS/NTP arrives while the readings wait in the buffer
    usleep(1000000);
    size_t before = telemetry_published();
    sim().broker_up = true;
    CHECK(wait_for([before] { return telemetry_published() >= before + 10; }, 20000), "buffered readings are sent");

    int fixed = 0, without = 0;
    for (const std::string& m : telemetry_from(before)) {
        uint64_t ms = pb_field(m, 4);
        if (!ms) without++;
        else if ((int64_t)ms >= dropped_at - 500 && (int64_t)ms < clock_at) fixed++;
    }
    CHECK(without == 0, "once the clock is set every buffered reading carries a time");
    CHECK(fixed >= 5, "readings taken before the clock was set get the time they were read");
    CHECK(no_gap(telemetry_from(before), 450), "the buffered readings come out in order, none lost");
}

// Never a clock: buffered readings say how old they are so the server can place them
static void scenario_no_clock_age() {
    sim().clock_valid = false;
    sim().ntp_ok = false;
    start_buffered();
    CHECK(wait_operational(), "reaches OPERATIONAL without a clock");
    usleep(1000000);
    broker_drop();
    usleep(3000000);
    size_t before = telemetry_published();
    sim().broker_up = true;
    CHECK(wait_for([before] { return telemetry_published() >= before + 14; }, 20000), "buffered readings are sent");

    auto sent = telemetry_from(before);
    uint64_t first_age = sent.empty() ? 0 : pb_field(sent[0], 5);
    bool no_time = true;
    for (const std::string& m : sent) if (pb_field(m, 3) || pb_field(m, 4)) no_time = false;
    CHECK(no_time, "no time is invented");
    CHECK(first_age >= 2500, "the oldest buffered reading says it is ~3 s old");
}

// A lock created on first use by two tasks at once can end up as two handles: all must exist before any task runs
static void scenario_locks_at_start() {
    provision();
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri       = "mqtt://broker:1883";
    s_cfg.keycloak_url          = "http://kc:8080";
    s_cfg.telemetry_interval_ms = 200;
    s_cfg.boot_timeout_s        = 3600;
    s_cfg.telemetry_buffer      = true;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
    CHECK(wait_operational(), "reaches OPERATIONAL");
    usleep(2000000);
    std::vector<std::string> by;
    { SimLock lock; by = sim().sync_created_by; }
    CHECK(!by.empty(), "the core created its locks");
    for (const std::string& name : by) {
        std::string what = "lock created by the core thread, not by [" + name + "]";
        CHECK(name == "core", what.c_str());
    }
}

static void scenario_badport() {
    gov_port_t broken = *posix_port::get();
    broken.mqtt_publish = nullptr;
    governance_hooks_t hooks = {};
    CHECK(governance_core_run(&broken, nullptr, &hooks) == GOV_ERR_INVALID_ARG, "refuses a port missing a required entry");
    CHECK(governance_core_run(nullptr, nullptr, &hooks) == GOV_ERR_INVALID_ARG, "refuses a NULL port");
}

static void provision_backup() {
    provision();
    kv_set("crypto_store", "wifi2_ssid", "spare");
    kv_set("crypto_store", "wifi2_pass", "12345678");
}

// Primary down, backup up: runs on the backup and says so
static void scenario_backup_fallback() {
    provision_backup();
    sim().ssids_down = {"lab"};
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL on the backup network");
    CHECK(connected_to("spare"), "connected to the backup");
    CHECK(wait_for([] { return published_containing("error/dev-1", "primary_ssid"); }, 8000), "reports WIFI_ON_BACKUP");
    CHECK(kv_get("crypto_store", "wifi_ssid") == "lab", "the primary stays the primary");
}

// Both up: always the primary, no warning
static void scenario_backup_unused() {
    provision_backup();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(connected_to("lab"), "connected to the primary");
    CHECK(!wait_for([] { return published_containing("error/dev-1", "primary_ssid"); }, 3000), "no backup warning");
}

// Last boot ran on the backup (WIFI_ON_BACKUP, code 32, still open): back on the primary it is resolved
static void scenario_backup_resolved() {
    provision_backup();
    kv_set("error_store", "active_mask_hi", "1");
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL on the primary");
    CHECK(wait_for([] { return logged("[WIFI_ON_BACKUP] marcado como resolvido"); }, 8000), "resolves WIFI_ON_BACKUP");
    CHECK(wait_for([] { return kv_get("error_store", "active_mask_hi") == "0"; }, 3000), "the stored mask no longer has it");
}

static void start_sleep_cycle() {
    gov_config_defaults(&s_cfg);
    s_cfg.telemetry_interval_ms      = 200;
    s_cfg.status_interval_ms         = 200;
    s_cfg.boot_timeout_s             = 3600;
    s_cfg.deep_sleep_cycle           = true;
    s_cfg.deep_sleep_wake_interval_s = 777;
    pthread_t t;
    pthread_create(&t, nullptr, cycle_thread, nullptr);
    pthread_detach(t);
}

static std::string networks_tried() {
    SimLock lock;
    std::string all;
    for (const auto& s : sim().net_ssids_tried) all += (all.empty() ? "" : ",") + s;
    return all;
}

// Primary lost while running: straight to the backup, without waiting for the broker retries or trying the primary again
static void scenario_backup_runtime() {
    provision_backup();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL on the primary");
    net_drop();
    CHECK(wait_for([] { return connected_to("spare"); }, 4000), "on the backup within seconds");
    CHECK(networks_tried() == "lab,spare", "the primary the driver gave up on is not tried again");
    CHECK(wait_for([] { return published_containing("error/dev-1", "primary_ssid"); }, 20000), "reports WIFI_ON_BACKUP");
    size_t before = telemetry_published();
    CHECK(wait_for([before] { return telemetry_published() > before + 5; }, 8000), "telemetry flows on the backup");
    CHECK(!logged("Não foi possível conectar"), "no WIFI_TIMEOUT");
    CHECK(sim().restarts == 0, "does not restart");
}

// The backup is lost later and the primary is back: returns to it and closes the warning
static void scenario_backup_runtime_return() {
    provision_backup();
    sim().ssids_down = {"lab"};
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL on the backup");
    { SimLock lock; sim().ssids_down.clear(); }
    net_drop();
    CHECK(wait_for([] { return connected_to("lab"); }, 4000), "back on the primary within seconds");
    CHECK(wait_for([] { return logged("[WIFI_ON_BACKUP] marcado como resolvido"); }, 3000), "resolves WIFI_ON_BACKUP");
}

// Both lost: one immediate try of the backup, then the usual 10 s pace, and it recovers
static void scenario_backup_runtime_both_down() {
    provision_backup();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL on the primary");
    { SimLock lock; sim().ssids_down = {"spare"}; }
    net_drop();
    CHECK(wait_for([] { return networks_tried() == "lab,spare"; }, 4000), "tries the backup at once");
    usleep(5000000);
    CHECK(networks_tried() == "lab,spare", "waits before trying again");
    CHECK(wait_for([] { return networks_tried() == "lab,spare,lab,spare"; }, 9000), "then tries both");
    { SimLock lock; sim().ssids_down.clear(); }
    CHECK(wait_for([] { return connected_to("lab"); }, 13000), "recovers on the primary");
    CHECK(sim().restarts == 0, "does not restart");
}

// Deep sleep: every wake starts on the primary and only then goes to the backup
static void scenario_backup_cycle() {
    provision_backup();
    sim().ssids_down = {"lab"};
    start_sleep_cycle();
    CHECK(wait_for([] { return sim().deep_sleep_s == 777; }, 20000), "publishes and sleeps");
    CHECK(networks_tried() == "lab,spare", "the primary first, then the backup, once each");
    CHECK(telemetry_published() >= 1, "the reading was sent on the backup");
    CHECK(kv_get("crypto_store", "wifi_ssid") == "lab", "the primary stays the primary");
}

// The wake after one spent on the backup: the primary first again
static void scenario_backup_cycle_next_wake() {
    provision_backup();
    kv_set("error_store", "active_mask_hi", "1");
    start_sleep_cycle();
    CHECK(wait_for([] { return sim().deep_sleep_s == 777; }, 20000), "publishes and sleeps");
    CHECK(networks_tried() == "lab", "only the primary was needed");
}

static void send_wifi_set(const char* ssid_json, const char* pass_json) {
    std::string cmd = std::string("{\"command\":\"WIFI_SET\",\"payload\":{\"ssid\":") + ssid_json +
                      ",\"password\":" + pass_json + "}}";
    broker_send("commands/dev-1", cmd);
}

static bool logged_anywhere(const char* text) {
    SimLock lock;
    if (logged(text)) return true;
    for (const auto& p : sim().published) if (p.data.find(text) != std::string::npos) return true;
    return false;
}

// WIFI_SET stores the backup network, keeps the current one and confirms without restarting
static void scenario_wifi_set() {
    provision();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    send_wifi_set("\"novo\"", "\"abcdefgh\"");
    CHECK(wait_for([] { return kv_get("crypto_store", "wifi2_ssid") == "novo"; }, 3000), "stores the backup SSID");
    CHECK(kv_get("crypto_store", "wifi2_pass") == "abcdefgh", "stores the backup password");
    CHECK(kv_get("crypto_store", "wifi_ssid") == "lab", "keeps the primary");
    CHECK(wait_for([] { return published_containing("status/dev-1", "WIFI_SET"); }, 3000), "confirms with COMMAND_COMPLETE");
    CHECK(sim().restarts == 0, "does not restart");
    CHECK(!logged_anywhere("abcdefgh"), "the password is never logged or published");
}

// Bad SSID or password: refused, nothing stored
static void scenario_wifi_set_invalid() {
    provision_backup();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    send_wifi_set("\"novo\"", "\"1234567\"");
    send_wifi_set("\"\"", "\"abcdefgh\"");
    send_wifi_set("\"123456789012345678901234567890123\"", "\"abcdefgh\"");
    send_wifi_set("\"novo\"", "\"1234567890123456789012345678901234567890123456789012345678901234\"");
    CHECK(wait_for([] { return published_containing("error/dev-1", "WIFI_SET"); }, 8000), "reports the refused command");
    CHECK(kv_get("crypto_store", "wifi2_ssid") == "spare", "the stored backup is untouched");
    CHECK(!published_containing("status/dev-1", "WIFI_SET"), "never confirms");
}

// Open network (empty password) and an SSID with quotes, backslash and accents
static void scenario_wifi_set_escaped() {
    provision();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    send_wifi_set("\"Casa \\\"2\\\" \\\\ ção\"", "\"\"");
    CHECK(wait_for([] { return kv_get("crypto_store", "wifi2_ssid") == "Casa \"2\" \\ ção"; }, 3000), "stores the SSID byte for byte");
    CHECK(kv_get("crypto_store", "wifi2_pass").empty(), "open network: empty password");
}

static const char* WIFI_SWITCH_CMD = "{\"command\":\"WIFI_SWITCH\",\"payload\":{}}";

// State left in NVS by the WIFI_SWITCH command right before its restart
static void seed_switch(int stage) {
    provision_backup();
    kv_set("crypto_store", "wifi_switch", std::to_string(stage));
    kv_set("command_store", "lastCommand", "WIFI_SWITCH");
    kv_set("command_store", "commandNotified", "0");
}

static bool networks_unchanged() {
    return kv_get("crypto_store", "wifi_ssid") == "lab" && kv_get("crypto_store", "wifi_pass") == "secret" &&
           kv_get("crypto_store", "wifi2_ssid") == "spare" && kv_get("crypto_store", "wifi2_pass") == "12345678";
}

static void start_core_switch_timeout(uint32_t timeout_s) {
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri             = "mqtt://broker:1883";
    s_cfg.keycloak_url                = "http://kc:8080";
    s_cfg.telemetry_interval_ms       = 200;
    s_cfg.status_interval_ms          = 200;
    s_cfg.boot_timeout_s              = 3600;
    s_cfg.wifi_switch_broker_timeout_s = timeout_s;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
}

// WIFI_SWITCH: remembers the request and restarts
static void scenario_wifi_switch_request() {
    provision_backup();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    broker_send("commands/dev-1", WIFI_SWITCH_CMD);
    CHECK(wait_for([] { return sim().restarts == 1; }, 8000), "restarts");
    CHECK(kv_get("crypto_store", "wifi_switch") == "1", "the switch is requested");
    CHECK(kv_get("command_store", "lastCommand") == "WIFI_SWITCH", "remembers the command");
}

// Sent twice before the restart: still a plain request, never "attempt in progress"
static void scenario_wifi_switch_twice() {
    provision_backup();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    broker_send("commands/dev-1", WIFI_SWITCH_CMD);
    broker_send("commands/dev-1", WIFI_SWITCH_CMD);
    CHECK(wait_for([] { return sim().restarts >= 1; }, 8000), "restarts");
    CHECK(kv_get("crypto_store", "wifi_switch") == "1", "the switch stays requested");
}

// No backup stored: refused, no restart
static void scenario_wifi_switch_no_backup() {
    provision();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    broker_send("commands/dev-1", WIFI_SWITCH_CMD);
    CHECK(wait_for([] { return published_containing("error/dev-1", "WIFI_SWITCH recusado"); }, 8000), "reports the refusal");
    CHECK(sim().restarts == 0, "does not restart");
    CHECK(kv_get("crypto_store", "wifi_switch").empty(), "nothing requested");
}

// Boot after the request, backup reaches the broker: networks swap and the command completes
static void scenario_wifi_switch_success() {
    seed_switch(1);
    start_core();
    CHECK(wait_for([] { return published_containing("status/dev-1", "WIFI_SWITCH"); }, 8000), "confirms with COMMAND_COMPLETE");
    CHECK(connected_to("spare"), "runs on the new network");
    CHECK(kv_get("crypto_store", "wifi_ssid") == "spare" && kv_get("crypto_store", "wifi_pass") == "12345678",
          "the backup is now the primary");
    CHECK(kv_get("crypto_store", "wifi2_ssid") == "lab" && kv_get("crypto_store", "wifi2_pass") == "secret",
          "the old primary is now the backup");
    CHECK(kv_get("crypto_store", "wifi_switch").empty() && kv_get("crypto_store", "wifi_old_ssid").empty(),
          "nothing of the switch is left");
    CHECK(!published_containing("error/dev-1", "primary_ssid"), "no backup warning: it was asked for");
}

// Wrong password on the new network: back on the old one, command failed
static void scenario_wifi_switch_bad_wifi() {
    seed_switch(1);
    sim().ssids_down = {"spare"};
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL on the old network");
    CHECK(connected_to("lab"), "back on the old network");
    CHECK(wait_for([] { return published_containing("error/dev-1", "\"reason\": \"wifi\""); }, 8000),
          "reports WIFI_SWITCH_FAILED (wifi)");
    CHECK(networks_unchanged(), "both networks unchanged");
    CHECK(kv_get("crypto_store", "wifi_switch").empty(), "the switch is over");
    CHECK(!published_containing("status/dev-1", "WIFI_SWITCH"), "never says the command completed");
}

// New network has no way to the broker: gives up after the timeout and restarts
static void scenario_wifi_switch_no_broker() {
    seed_switch(1);
    sim().broker_up = false;
    start_core_switch_timeout(2);
    CHECK(wait_for([] { return sim().restarts == 1; }, 12000), "restarts after the broker timeout");
    CHECK(kv_get("crypto_store", "wifi_switch") == "3", "remembers why");
    CHECK(networks_unchanged(), "both networks unchanged");
}

// Boot after that restart: back on the old network, reason broker
static void scenario_wifi_switch_after_broker_timeout() {
    seed_switch(3);
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(connected_to("lab"), "back on the old network");
    CHECK(wait_for([] { return published_containing("error/dev-1", "\"reason\": \"broker\""); }, 8000),
          "reports WIFI_SWITCH_FAILED (broker)");
    CHECK(networks_unchanged(), "both networks unchanged");
    CHECK(first_ssid_tried() == "lab", "does not try the new network again");
}

// Restarted in the middle of the attempt (power, watchdog): treated as a failure
static void scenario_wifi_switch_after_reboot() {
    seed_switch(2);
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(connected_to("lab"), "back on the old network");
    CHECK(wait_for([] { return published_containing("error/dev-1", "\"reason\": \"reboot\""); }, 8000),
          "reports WIFI_SWITCH_FAILED (reboot)");
    CHECK(networks_unchanged(), "both networks unchanged");
}

// Power lost while the networks were being swapped: the next boot finishes the swap
static void scenario_wifi_switch_swap_interrupted() {
    seed_switch(4);
    kv_set("crypto_store", "wifi_old_ssid", "lab");
    kv_set("crypto_store", "wifi_old_pass", "secret");
    kv_set("crypto_store", "wifi_ssid", "spare");       // primary already written
    kv_set("crypto_store", "wifi_pass", "12345678");    // backup still the new network
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(kv_get("crypto_store", "wifi_ssid") == "spare" && kv_get("crypto_store", "wifi2_ssid") == "lab" &&
          kv_get("crypto_store", "wifi2_pass") == "secret", "the swap is finished");
    CHECK(connected_to("spare"), "runs on the new network");
    CHECK(wait_for([] { return published_containing("status/dev-1", "WIFI_SWITCH"); }, 8000), "confirms the command");
}

// ── PLATFORM_SET ────────────────────────────────────────────────────────────

static void send_platform(const char* mqtt, const char* kc, const char* realm) {
    broker_send("commands/dev-1", std::string("{\"command\":\"PLATFORM_SET\",\"payload\":{\"mqtt_uri\":\"") + mqtt +
                "\",\"keycloak_url\":\"" + kc + "\",\"realm\":\"" + realm + "\"}}");
}

static std::string plat(const char* key) { return kv_get("crypto_store", key); }

static bool platform_is(const char* mqtt, const char* kc, const char* realm) {
    return plat("plat_mqtt") == mqtt && plat("plat_kc") == kc && plat("plat_realm") == realm;
}
static bool nothing_staged() {
    return plat("plat_switch").empty() && plat("plat2_mqtt").empty() && plat("plat2_kc").empty() && plat("plat2_realm").empty();
}
static bool on_old_platform() { return platform_is("mqtt://broker:1883", "http://kc:8080", "IOT-REALM"); }
static bool on_new_platform() { return platform_is("mqtts://new:8883", "https://newkc", "NEW-REALM"); }

static void provision_platform() {
    provision();
    kv_set("crypto_store", "plat_mqtt",  "mqtt://broker:1883");
    kv_set("crypto_store", "plat_kc",    "http://kc:8080");
    kv_set("crypto_store", "plat_realm", "IOT-REALM");
}

// State left in NVS by the PLATFORM_SET command right before its restart
static void seed_platform(int stage) {
    provision_platform();
    kv_set("crypto_store", "plat2_mqtt",  "mqtts://new:8883");
    kv_set("crypto_store", "plat2_kc",    "https://newkc");
    kv_set("crypto_store", "plat2_realm", "NEW-REALM");
    kv_set("crypto_store", "plat_switch", std::to_string(stage));
    kv_set("command_store", "lastCommand", "PLATFORM_SET");
    kv_set("command_store", "commandNotified", "0");
}

static std::string first_of(const std::vector<std::string>& v) { SimLock lock; return v.empty() ? "" : v.front(); }

static void start_core_platform_timeout(uint32_t timeout_s, bool cycle = false) {
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri           = "mqtt://compiled:1883";
    s_cfg.keycloak_url              = "http://compiled:8080";
    s_cfg.telemetry_interval_ms     = 200;
    s_cfg.status_interval_ms        = 200;
    s_cfg.boot_timeout_s            = 3600;
    s_cfg.jwt_retry_s               = 1;
    s_cfg.platform_switch_timeout_s = timeout_s;
    s_cfg.deep_sleep_cycle          = cycle;
    s_cfg.deep_sleep_stall_s        = 3;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
}

// The stored address wins over the compiled one
static void scenario_platform_stored() {
    provision_platform();
    start_core_platform_timeout(60);
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(first_of(sim().token_urls) == "http://kc:8080/realms/IOT-REALM/protocol/openid-connect/token", "token from the stored Keycloak");
    CHECK(first_of(sim().mqtt_uris) == "mqtt://broker:1883", "connects to the stored broker");
}

// An incomplete address is ignored as a whole, never mixed with the compiled one
static void scenario_platform_incomplete() {
    provision_platform();
    kv_set("crypto_store", "plat_kc", "");
    start_core_platform_timeout(60);
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(first_of(sim().mqtt_uris) == "mqtt://compiled:1883", "uses the compiled address");
}

// The command is stored apart and the device restarts to try it
static void scenario_platform_request() {
    provision_platform();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    send_platform("mqtts://new:8883", "https://newkc/", "NEW-REALM");
    CHECK(wait_for([] { return sim().restarts == 1; }, 8000), "restarts");
    CHECK(plat("plat_switch") == "1", "the change is requested");
    CHECK(plat("plat2_mqtt") == "mqtts://new:8883" && plat("plat2_kc") == "https://newkc" && plat("plat2_realm") == "NEW-REALM",
          "the new address is stored apart, without the trailing slash");
    CHECK(on_old_platform(), "the address in use is untouched");
    CHECK(kv_get("command_store", "lastCommand") == "PLATFORM_SET", "remembers the command");
}

static void scenario_platform_invalid() {
    provision_platform();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    std::string longUrl = "http://" + std::string(200, 'a');
    send_platform("http://new:8883", "https://newkc", "R");
    send_platform("mqtt://", "https://newkc", "R");
    send_platform("mqtt://new:1883", "ftp://newkc", "R");
    send_platform("mqtt://new:1883", longUrl.c_str(), "R");
    send_platform("mqtt://ne w:1883", "https://newkc", "R");
    send_platform("mqtt://new:1883", "https://newkc", "");
    send_platform("mqtt://new:1883", "https://newkc", "a/b");
    broker_send("commands/dev-1", "{\"command\":\"PLATFORM_SET\",\"payload\":{\"mqtt_uri\":\"mqtt://new:1883\"}}");
    CHECK(wait_for([] { return published_containing("error/dev-1", "PLATFORM_SET recusado"); }, 8000), "reports the refusal");
    usleep(6000000);
    CHECK(sim().restarts == 0 && nothing_staged(), "nothing stored, no restart");
}

// Another change already on its way: refused
static void scenario_platform_busy() {
    provision_platform();
    kv_set("crypto_store", "wifi2_ssid", "spare");
    sim().ota_download_ms = 4000;
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    broker_send("commands/dev-1/update", UPDATE_CMD);
    send_platform("mqtts://new:8883", "https://newkc", "NEW-REALM");
    CHECK(nothing_staged(), "refused during an update");
    CHECK(wait_for([] { return sim().restarts == 1; }, 12000), "the update goes on");
}

static void scenario_platform_busy_wifi() {
    provision_platform();
    kv_set("crypto_store", "wifi2_ssid", "spare");
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    broker_send("commands/dev-1", WIFI_SWITCH_CMD);
    send_platform("mqtts://new:8883", "https://newkc", "NEW-REALM");
    CHECK(nothing_staged(), "refused with a network change pending");
}

static void scenario_platform_busy_unconfirmed() {
    provision_platform();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    sim().ota_pending_verify = true;
    send_platform("mqtts://new:8883", "https://newkc", "NEW-REALM");
    CHECK(nothing_staged(), "refused while the image is not confirmed");
}

// Token and broker of the new address answer: it becomes the address, confirmed there
static void scenario_platform_success() {
    seed_platform(1);
    sim().has_identity = true;
    start_core_platform_timeout(60);
    CHECK(wait_for([] { return published_containing("status/dev-1", "PLATFORM_SET"); }, 8000), "confirms with COMMAND_COMPLETE");
    CHECK(on_new_platform() && nothing_staged(), "the new address is the one in use, nothing left of the change");
    CHECK(first_of(sim().token_urls).rfind("https://newkc/realms/NEW-REALM/", 0) == 0, "never asked the old Keycloak");
    CHECK(first_of(sim().mqtt_uris) == "mqtts://new:8883", "never connected to the old broker");
    CHECK(sim().identity["plat_mqtt"] == "mqtts://new:8883", "the identity copy has the new address");
    CHECK(wait_operational(), "goes on working");
    CHECK(sim().restarts == 0, "no extra restart");
}

// Never answers: back to the old address after the timeout. stage says why
static void platform_fails(int stage, const char* what) {
    start_core_platform_timeout(3);
    // the error handler waits up to 15 s for the broker before the main loop looks at the clock
    CHECK(wait_for([] { return sim().restarts == 1; }, 25000), "restarts after the timeout");
    CHECK(plat("plat_switch") == std::to_string(stage), what);
    CHECK(on_old_platform(), "the address in use is untouched");
}
static void scenario_platform_no_keycloak() { seed_platform(1); sim().hosts_down = {"newkc"}; platform_fails(3, "no token"); }
static void scenario_platform_secret_refused() { seed_platform(1); sim().secret_ok = false; platform_fails(3, "no token"); }
static void scenario_platform_no_broker() { seed_platform(1); sim().hosts_down = {"new:8883"}; platform_fails(4, "no broker"); }

// Boot after a failed attempt
static void platform_returned(int stage, const char* reason) {
    seed_platform(stage);
    start_core_platform_timeout(60);
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(first_of(sim().mqtt_uris) == "mqtt://broker:1883", "on the old address");
    CHECK(wait_for([reason] { return published_containing("error/dev-1", reason); }, 8000), reason);
    CHECK(on_old_platform() && nothing_staged(), "nothing left of the change");
    CHECK(!published_containing("status/dev-1", "PLATFORM_SET"), "never says the command completed");
}
static void scenario_platform_after_no_token()  { platform_returned(3, "\"reason\": \"token\""); }
static void scenario_platform_after_no_broker() { platform_returned(4, "\"reason\": \"broker\""); }
static void scenario_platform_after_reboot()    { platform_returned(2, "\"reason\": \"reboot\""); }

// Power lost while the new address was being written: the next boot finishes it
static void scenario_platform_commit_interrupted() {
    seed_platform(5);
    kv_set("crypto_store", "plat_mqtt", "mqtts://new:8883");
    start_core_platform_timeout(60);
    CHECK(wait_for([] { return published_containing("status/dev-1", "PLATFORM_SET"); }, 8000), "confirms the command");
    CHECK(on_new_platform() && nothing_staged(), "the change is finished");
    CHECK(first_of(sim().mqtt_uris) == "mqtts://new:8883", "connects to the new broker");
}

// No Wi-Fi says nothing about the new address: the clock only runs with a network
static void scenario_platform_no_wifi() {
    seed_platform(1);
    sim().net_up = false;
    start_core_platform_timeout(3);
    usleep(8000000);
    CHECK(sim().restarts == 0, "does not give up without a network");
    sim().net_up = true;
    CHECK(wait_for([] { return published_containing("status/dev-1", "PLATFORM_SET"); }, 25000), "tries once the network is back");
    CHECK(on_new_platform(), "on the new address");
}

// Deep sleep cycle: stays awake while it tries, and a wake without Wi-Fi leaves the attempt for the next one
static void scenario_platform_cycle() {
    seed_platform(1);
    sim().hosts_down = {"new:8883"};
    start_core_platform_timeout(6, true);
    CHECK(wait_for([] { return sim().restarts == 1; }, 15000), "gives up by the platform timeout");
    CHECK(sim().deep_sleep_s == -1, "does not sleep in the middle of the attempt");
}
static void scenario_platform_cycle_no_wifi() {
    seed_platform(1);
    sim().net_up = false;
    start_core_platform_timeout(60, true);
    CHECK(wait_for([] { return sim().deep_sleep_s > 0; }, 20000), "sleeps without a network");
    CHECK(plat("plat_switch") == "1", "the next wake tries again");
}

// ── identity copy ───────────────────────────────────────────────────────────

static void scenario_identity_restored() {
    provision_platform();
    sim().has_identity = true;
    // the copy as an earlier boot left it
    CHECK(gov_identity_sync(posix_port::get()->identity), "copy made");
    sim().kv_broken = true;
    start_core_platform_timeout(60);
    CHECK(wait_operational(), "comes back by itself with an unreadable NVS");
    CHECK(sim().kv_resets == 1, "the NVS was erased once");
    CHECK(kv_get("crypto_store", "client_secret") == "s3cr3t" && kv_get("main_store", "fw_version") == "1.0", "identity and version are back");
    CHECK(wait_for([] { return published_containing("error/dev-1", "Identidade restaurada"); }, 8000), "reports IDENTITY_RESTORED");
}

static void scenario_identity_unreadable() {
    provision();
    sim().has_identity = true;
    sim().kv_broken = true;
    start_core();
    CHECK(wait_for([] { return sim().restarts == 1; }, 45000), "restarts, so an older image can take over");
    CHECK(sim().kv_resets == 0 && kv_get("crypto_store", "device_id") == "dev-1", "nothing was erased");
}

static void scenario_identity_follows_wifi_set() {
    provision();
    sim().has_identity = true;
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(sim().identity["device_id"] == "dev-1" && sim().identity["valid"] == "1", "copied at boot");
    send_wifi_set("\"novo\"", "\"abcdefgh\"");
    CHECK(wait_for([] { return sim().identity["wifi2_ssid"] == "novo" && sim().identity["valid"] == "1"; }, 5000), "the copy follows WIFI_SET");
}

// No backup stored: same as before, never tries an empty network
static void scenario_no_backup() {
    provision();
    sim().ssids_down = {"lab"};
    start_core();
    CHECK(wait_for([] { return sim().net_ssids_tried.size() >= 2; }, 15000), "keeps retrying the primary");
    bool empty = false;
    { SimLock lock; for (const auto& s : sim().net_ssids_tried) if (s.empty()) empty = true; }
    CHECK(!empty, "never tries an empty SSID");
    CHECK(logged("Timeout ao conectar em [lab]"), "reports the primary timeout");
}


static int logged_count(const char* text) {
    SimLock lock;
    int n = 0;
    for (const auto& l : sim().log) if (l.find(text) != std::string::npos) n++;
    return n;
}

// Keycloak and broker both away from boot (platform down)
static void start_platform_down(bool cycle, uint32_t boot_timeout_s) {
    provision();
    sim().kc_up = false;
    sim().broker_up = false;
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri            = "mqtt://broker:1883";
    s_cfg.keycloak_url               = "http://kc:8080";
    s_cfg.telemetry_interval_ms      = 200;
    s_cfg.status_interval_ms         = 200;
    s_cfg.boot_timeout_s             = boot_timeout_s;
    s_cfg.telemetry_buffer           = true;
    s_cfg.jwt_retry_s                = 2;
    s_cfg.deep_sleep_cycle           = cycle;
    s_cfg.deep_sleep_wake_interval_s = 777;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
}

// Plugged-in device, platform down at boot: reads and keeps, asks for the token every jwt_retry_s, sends all once back
static void scenario_platform_down_boot() {
    start_platform_down(false, 8);   // the simulated boot takes ~5 s
    CHECK(wait_for([] { return logged("leitura guardada"); }, 10000), "reads the sensors and keeps the readings");
    int asked_before = sim().token_requests;
    usleep(8000000);
    CHECK(sim().restarts == 0, "no restart past the boot timeout");
    int asked = sim().token_requests - asked_before;
    printf("    token requests in 8 s: %d\n", asked);
    CHECK(asked >= 3 && asked <= 5, "asks Keycloak about every jwt_retry_s (2 s), not in a loop");

    int kept = logged_count("leitura guardada");
    sim().kc_up = true;
    sim().broker_up = true;
    CHECK(wait_for([] { for (auto& t : sim().subscriptions) if (t == "commands/dev-1/#") return true; return false; }, 8000),
          "once the platform is back the boot audit runs (subscribes to its commands)");
    CHECK(wait_for([] { return published_on("status/dev-1"); }, 5000), "publishes status");
    CHECK(wait_for([kept] { return (int)telemetry_published() >= kept; }, 20000), "every reading kept while offline is sent");
    CHECK(no_gap(telemetry_from(0), 450), "none lost, in order");
    CHECK(sim().restarts == 0, "no restart");
}

// Deep sleep cycle, platform down: one try, then sleeps instead of staying awake until the boot timeout
static void scenario_platform_down_cycle() {
    start_platform_down(true, 3600);
    CHECK(wait_for([] { return sim().deep_sleep_s == 777; }, 10000), "sleeps for the configured interval");
    CHECK(sim().token_requests == 1, "asked for the token once");
    CHECK(kv_get("main_store", "hib_reason") == "DEEP_SLEEP", "records a normal cycle sleep");
}

// A new image not confirmed yet still restarts at the boot timeout, so the bootloader rolls it back
static void scenario_platform_down_new_image() {
    sim().ota_pending_verify = true;
    start_platform_down(false, 3);
    CHECK(wait_for([] { return sim().restarts == 1; }, 8000), "restarts when the update was never confirmed");
}

// Keycloak down while the broker comes back: the token still valid is used to reconnect
static void scenario_kc_down_cached_token() {
    start_buffered();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    usleep(1000000);
    sim().kc_up = false;
    broker_drop();
    usleep(2000000);
    size_t before = telemetry_published();
    sim().broker_up = true;
    CHECK(wait_for([before] { return telemetry_published() > before + 3; }, 20000),
          "reconnects with the token it still has");
}


// Plugged-in device booting with no Wi-Fi: reads and keeps, retries the network, sends all once it is back
static void scenario_no_wifi_boot() {
    start_platform_down(false, 8);
    sim().kc_up = true;
    sim().broker_up = true;
    sim().net_up = false;
    CHECK(wait_for([] { return logged("leitura guardada"); }, 10000), "reads the sensors and keeps the readings");
    size_t tried = ssids_tried();
    usleep(12000000);   // the error handler waits 10 s between network attempts
    CHECK(sim().restarts == 0, "no restart past the boot timeout");
    CHECK(ssids_tried() > tried, "keeps trying the network");

    int kept = logged_count("leitura guardada");
    sim().net_up = true;
    CHECK(wait_for([] { for (auto& t : sim().subscriptions) if (t == "commands/dev-1/#") return true; return false; }, 20000),
          "once the network is back it connects and runs the boot audit");
    CHECK(wait_for([kept] { return (int)telemetry_published() >= kept; }, 20000), "every reading kept without Wi-Fi is sent");
    CHECK(no_gap(telemetry_from(0), 450), "none lost, in order");
    CHECK(sim().restarts == 0, "no restart");
}

// Deep sleep cycle with no Wi-Fi: one try, then sleeps
static void scenario_no_wifi_cycle() {
    start_platform_down(true, 3600);
    sim().kc_up = true;
    sim().broker_up = true;
    sim().net_up = false;
    CHECK(wait_for([] { return sim().deep_sleep_s == 777; }, 20000), "sleeps for the configured interval");
    CHECK(kv_get("main_store", "hib_reason") == "DEEP_SLEEP", "records a normal cycle sleep");
}


// ── Telemetry buffer in flash ───────────────────────────────────────────────

static FlashRing::Meta timed() { return {0, 1, true}; }

static bool ring_push(FlashRing& r, const std::string& text) {
    return r.push((const uint8_t*)text.data(), text.size(), timed());
}

// Oldest unsent record as text, "" when empty; pops it when asked
static std::string ring_take(FlashRing& r, bool pop = true) {
    uint8_t buf[FlashRing::MAX_DATA];
    size_t len = 0;
    uint32_t seq = 0;
    FlashRing::Meta m;
    if (!r.peek(buf, &len, &seq, &m)) return "";
    if (pop) r.pop(seq);
    return std::string((const char*)buf, len);
}

static void scenario_flash_ring_order() {
    FlashRing r;
    CHECK(r.attach(tlm_store()), "attaches to a blank region");
    CHECK(r.capacity() == 128, "64 KB hold 128 readings");
    for (int i = 0; i < 10; i++) ring_push(r, "m" + std::to_string(i));
    CHECK(r.count() == 10, "keeps 10");
    bool order = true;
    for (int i = 0; i < 10; i++) if (ring_take(r) != "m" + std::to_string(i)) order = false;
    CHECK(order, "comes out oldest first");
    CHECK(r.count() == 0 && ring_take(r).empty(), "empty after sending all");
}

// A reboot (new ring over the same flash) resumes with what was not sent yet
static void scenario_flash_ring_reboot() {
    {
        FlashRing r;
        r.attach(tlm_store());
        for (int i = 0; i < 10; i++) ring_push(r, "m" + std::to_string(i));
        for (int i = 0; i < 3; i++) ring_take(r);
    }
    FlashRing r;
    CHECK(r.attach(tlm_store()), "attaches after the reboot");
    CHECK(r.count() == 7, "the 7 not sent are still there");
    CHECK(ring_take(r) == "m3", "resumes at the oldest not sent");
    ring_push(r, "after");
    std::string last;
    for (std::string t = ring_take(r); !t.empty(); t = ring_take(r)) last = t;
    CHECK(last == "after", "a new reading goes after the kept ones");
}

// Full: the oldest go, the newest stay, in order
static void scenario_flash_ring_full() {
    FlashRing r;
    r.attach(tlm_store());
    for (int i = 0; i < 200; i++) ring_push(r, "m" + std::to_string(i));
    CHECK(r.count() >= 120 && r.count() <= 128, "holds about its capacity");
    CHECK(r.dropped() + r.count() == 200, "every reading is either kept or counted as dropped");
    std::string first = ring_take(r, false);
    int at = atoi(first.c_str() + 1);
    bool order = true;
    for (int i = at; i < 200; i++) if (ring_take(r) != "m" + std::to_string(i)) order = false;
    CHECK(at >= 72 && order, "the newest readings stay, in order");
}

// Power cut at any point of a write: that reading is lost, the others and the next ones are fine
static void scenario_flash_ring_power_cut() {
    bool all_ok = true;
    for (long cut : {0L, 1L, 20L, 100L, 300L, 424L, 427L}) {
        sim().tlm.clear();
        sim().tlm_cut_after = -1;
        {
            FlashRing r;
            r.attach(tlm_store());
            for (int i = 0; i < 5; i++) ring_push(r, "m" + std::to_string(i));
            sim().tlm_cut_after = cut;
            ring_push(r, std::string(400, 'x'));
        }
        sim().tlm_cut_after = -1;
        FlashRing r;
        r.attach(tlm_store());
        ring_push(r, "next");
        std::vector<std::string> got;
        for (std::string t = ring_take(r); !t.empty(); t = ring_take(r)) got.push_back(t);
        bool ok = got.size() == 6 && got[0] == "m0" && got[4] == "m4" && got[5] == "next";
        if (!ok) { printf("    cut after %ld bytes: %zu records\n", cut, got.size()); all_ok = false; }
    }
    CHECK(all_ok, "a cut anywhere in a write loses only that reading");
}

// A slot whose content no longer matches its checksum is skipped
static void scenario_flash_ring_corrupt() {
    {
        FlashRing r;
        r.attach(tlm_store());
        for (int i = 0; i < 5; i++) ring_push(r, "m" + std::to_string(i));
    }
    sim().tlm[2 * FlashRing::SLOT + FlashRing::HEADER] ^= 0x01;   // flips a bit of m2
    FlashRing r;
    r.attach(tlm_store());
    std::vector<std::string> got;
    for (std::string t = ring_take(r); !t.empty(); t = ring_take(r)) got.push_back(t);
    CHECK(got.size() == 4 && got[1] == "m1" && got[2] == "m3", "skips the corrupt reading, keeps the rest");
    CHECK(r.dropped() == 1, "counts it as dropped");
}

// Several laps around the region with reboots in between
static void scenario_flash_ring_laps() {
    int next = 0, expect = 0;
    bool order = true;
    for (int boot = 0; boot < 6; boot++) {
        FlashRing r;
        r.attach(tlm_store());
        for (int i = 0; i < 90; i++) ring_push(r, "m" + std::to_string(next++));
        for (int i = 0; i < 90; i++) {
            std::string t = ring_take(r);
            if (t != "m" + std::to_string(expect++)) order = false;
        }
    }
    CHECK(order, "540 readings over 4 laps and 6 reboots, none lost, in order");
}

// Readings a previous boot left in flash go out first; one without a valid time from another boot is discarded
static void scenario_flash_previous_boot() {
    sim().has_tlm_store = true;
    {
        FlashRing r;
        r.attach(tlm_store());
        for (int i = 0; i < 5; i++) ring_push(r, "PREV-" + std::to_string(i));
        std::string untimed = "NOTIME";
        r.push((const uint8_t*)untimed.data(), untimed.size(), {123, 999, false});
    }
    start_buffered();
    CHECK(wait_for([] { return telemetry_published() >= 8; }, 15000), "publishes");
    auto sent = telemetry_from(0);
    bool order = sent.size() >= 5;
    for (int i = 0; order && i < 5; i++) if (sent[i] != "PREV-" + std::to_string(i)) order = false;
    CHECK(order, "the kept readings go first, in order");
    bool untimed = false;
    for (auto& m : sent) if (m.find("NOTIME") != std::string::npos) untimed = true;
    CHECK(!untimed, "a reading without a valid time from another boot is not sent");
    CHECK(logged("sem hora valida"), "and the discard is logged");
}

static void start_flash_cycle(bool net_up) {
    provision();
    sim().has_tlm_store = true;
    sim().net_up = net_up;
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri            = "mqtt://broker:1883";
    s_cfg.keycloak_url               = "http://kc:8080";
    s_cfg.telemetry_interval_ms      = 200;
    s_cfg.status_interval_ms         = 200;
    s_cfg.boot_timeout_s             = 3600;
    s_cfg.telemetry_buffer           = true;
    s_cfg.deep_sleep_cycle           = true;
    s_cfg.deep_sleep_wake_interval_s = 777;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
}

static size_t flash_kept() {
    FlashRing r;
    r.attach(tlm_store());
    return r.count();
}

// Deep sleep cycle with no Wi-Fi: reads once, keeps it in flash and sleeps
static void scenario_flash_cycle_offline() {
    start_flash_cycle(false);
    CHECK(wait_for([] { return sim().deep_sleep_s == 777; }, 20000), "sleeps for the configured interval");
    CHECK(kv_get("main_store", "hib_reason") == "DEEP_SLEEP", "records a normal cycle sleep");
    CHECK(flash_kept() == 1, "the reading of this cycle is in flash");
}

// Deep sleep cycle with the platform up: sends the kept readings and this one, then sleeps
static void scenario_flash_cycle_drain() {
    sim().has_tlm_store = true;
    {
        FlashRing r;
        r.attach(tlm_store());
        for (int i = 0; i < 20; i++) ring_push(r, "PREV-" + std::to_string(i));
    }
    start_flash_cycle(true);
    CHECK(wait_for([] { return sim().deep_sleep_s == 777; }, 30000), "sleeps for the configured interval");
    CHECK(kv_get("main_store", "hib_reason") == "DEEP_SLEEP", "records a normal cycle sleep");
    CHECK(telemetry_published() == 21, "the 20 kept and the reading of this cycle were sent");
    CHECK(flash_kept() == 0, "nothing left in flash");
}


// ── Runtime faults ──────────────────────────────────────────────────────────

// UPDATE with an empty version or SHA: refused, and the device keeps reporting
static void scenario_update_empty_version() {
    provision();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    broker_send("commands/dev-1/update",
                "{\"command\":\"UPDATE\",\"payload\":{\"version\":\"\",\"url\":\"http://files/fw.bin\",\"versionSHA\":\"sha-2.0\"}}");
    usleep(1500000);
    size_t tele = telemetry_published(), status = 0;
    { SimLock lock; for (auto& p : sim().published) if (p.topic.rfind("status/", 0) == 0) status++; }
    usleep(3000000);
    size_t status_after = 0;
    { SimLock lock; for (auto& p : sim().published) if (p.topic.rfind("status/", 0) == 0) status_after++; }
    CHECK(telemetry_published() > tele + 5, "keeps publishing telemetry");
    CHECK(status_after > status + 5, "keeps publishing status");
    CHECK(published_on("error/dev-1"), "reports the refused update");
}

// A command this firmware does not know: refused out loud, so the platform does not wait for the timeout
static void scenario_unknown_command() {
    provision();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    broker_send("commands/dev-1", "{\"command\":\"MAKE_COFFEE\",\"payload\":{}}");
    CHECK(wait_for([] { return published_containing("error/dev-1", "\"command\": \"MAKE_COFFEE\""); }, 8000), "reports the refused command");
    CHECK(!published_containing("status/dev-1", "MAKE_COFFEE"), "never confirms");
    CHECK(wait_operational(), "stays operational");
    CHECK(sim().restarts == 0, "does not restart");
}

// A second UPDATE while the first is still downloading never starts a second download,
// even after a broker reconnect in between
static void scenario_update_while_downloading() {
    sim().ota_download_ms = 25000;
    provision();
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    broker_send("commands/dev-1/update", UPDATE_CMD);
    CHECK(wait_for([] { return sim().ota_running == 1; }, 3000), "the download starts");
    broker_drop();
    usleep(500000);
    sim().broker_up = true;
    size_t before = published_count();
    CHECK(wait_for([before] { return sim().published.size() > before; }, 15000), "back on the broker mid-download");
    usleep(1000000);
    broker_send("commands/dev-1/update", UPDATE_CMD);
    usleep(2000000);
    printf("    downloads at once: %d\n", (int)sim().ota_max_parallel);
    CHECK(sim().ota_max_parallel == 1, "never two downloads at once");
}

// Preventive JWT refresh reconnects at once: no 5-10 s outage jitter (no buffer, 200 ms readings)
static void scenario_jwt_refresh_gap() {
    provision();
    sim().token_ttl_s = 75;   // refresh after 60 s (the floor)
    gov_config_defaults(&s_cfg);
    s_cfg.mqtt_broker_uri       = "mqtt://broker:1883";
    s_cfg.keycloak_url          = "http://kc:8080";
    s_cfg.telemetry_interval_ms = 200;
    s_cfg.status_interval_ms    = 200;
    s_cfg.boot_timeout_s        = 3600;
    pthread_t t;
    pthread_create(&t, nullptr, core_thread, nullptr);
    pthread_detach(t);
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(wait_for([] { return logged("JWT renovado: reconectando"); }, 80000), "refreshes the token");
    usleep(15000000);
    auto msgs = telemetry_from(0);
    uint64_t worst = 0;
    for (size_t k = 1; k < msgs.size(); k++) {
        uint64_t a = pb_field(msgs[k - 1], 4), b = pb_field(msgs[k], 4);
        if (a && b > a && b - a > worst) worst = b - a;
    }
    printf("    longest telemetry gap: %llu ms (interval 200 ms)\n", (unsigned long long)worst);
    CHECK(worst < 2000, "off the broker for under 2 s, shorter than a field telemetry interval (was ~11 s)");
}


// A token still well within its lifetime is reused on reconnect (Keycloak is not asked on every broker blip)
static void scenario_token_reused_on_reconnect() {
    provision();
    start_core();   // token lifetime 300 s, default renewal margin
    CHECK(wait_operational(), "reaches OPERATIONAL");
    int asked = sim().token_requests;
    for (int i = 0; i < 2; i++) {
        size_t before = telemetry_published();
        broker_drop();
        usleep(300000);
        sim().broker_up = true;
        CHECK(wait_for([before] { return telemetry_published() > before + 2; }, 20000), "reconnects");
    }
    printf("    token requests for 2 reconnects: %d\n", sim().token_requests - asked);
    CHECK(sim().token_requests == asked, "the token in hand is reused");
}

// error/{id} messages of one code (field 6), only the resolutions (field 10) or only the reports
static size_t errors_of(uint32_t code, bool resolved) {
    SimLock lock;
    size_t n = 0;
    for (const auto& p : sim().published)
        if (p.topic == "error/dev-1" && pb_field(p.data, 6) == code && (pb_field(p.data, 10) != 0) == resolved) n++;
    return n;
}

static const uint32_t HTTP_FAIL = 14;   // ErrorCode::HTTP_REQUEST_FAIL, bit 0x4000 of the stored mask

// Keycloak away at boot: the error is closed by the first token that arrives, not before
static void scenario_http_error_resolved() {
    start_platform_down(false, 3600);
    sim().broker_up = true;
    CHECK(wait_for([] { return kv_get("error_store", "active_mask") == "16384"; }, 10000), "HTTP_REQUEST_FAIL is open");
    usleep(5000000);   // two more failed requests
    CHECK(kv_get("error_store", "active_mask") == "16384", "stays open while Keycloak is away");
    sim().kc_up = true;
    CHECK(wait_for([] { return errors_of(HTTP_FAIL, true) == 1; }, 15000), "tells the platform it is over");
    CHECK(errors_of(HTTP_FAIL, false) >= 1, "after having reported it");
    CHECK(kv_get("error_store", "active_mask") == "0", "the stored mask no longer has it");
    usleep(3000000);
    CHECK(errors_of(HTTP_FAIL, true) == 1, "told once");
}

// Error left open by an earlier boot: the token of this boot closes it
static void scenario_http_error_from_earlier_boot() {
    provision();
    kv_set("error_store", "active_mask", "16384");
    start_core();
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(wait_for([] { return errors_of(HTTP_FAIL, true) == 1; }, 8000), "tells the platform it is over");
    CHECK(kv_get("error_store", "active_mask") == "0", "the stored mask no longer has it");
}

// Same in a deep sleep cycle: told before going back to sleep
static void scenario_http_error_cycle() {
    provision();
    kv_set("error_store", "active_mask", "16384");
    start_sleep_cycle();
    CHECK(wait_for([] { return sim().deep_sleep_s == 777; }, 20000), "publishes and sleeps");
    CHECK(errors_of(HTTP_FAIL, true) == 1, "the resolution went out before sleeping");
    CHECK(telemetry_published() >= 1, "and so did the reading");
}

int main(int argc, char** argv) {
    std::string name = argc > 1 ? argv[1] : "";
    printf("%s\n", name.c_str());
    if      (name == "full")     scenario_full();
    else if (name == "minimal")  scenario_minimal();
    else if (name == "nohttp")   scenario_nohttp();
    else if (name == "cycle")    scenario_cycle();
    else if (name == "badport")  scenario_badport();
    else if (name == "platform") scenario_platform();
    else if (name == "platform_overlap") scenario_platform_overlap();
    else if (name == "platform_dedupe")  scenario_platform_dedupe();
    else if (name == "boot_timeout_operational") scenario_boot_timeout_operational();
    else if (name == "boot_timeout_stuck")       scenario_boot_timeout_stuck();
    else if (name == "watched")                  scenario_watched();
    else if (name == "locks_at_start")           scenario_locks_at_start();
    else if (name == "buffer_outage")            scenario_buffer_outage();
    else if (name == "reading_time")             scenario_reading_time();
    else if (name == "no_clock")                 scenario_no_clock();
    else if (name == "no_clock_age")             scenario_no_clock_age();
    else if (name == "backup_fallback")          scenario_backup_fallback();
    else if (name == "backup_unused")            scenario_backup_unused();
    else if (name == "backup_resolved")          scenario_backup_resolved();
    else if (name == "backup_cycle")             scenario_backup_cycle();
    else if (name == "backup_cycle_next_wake")   scenario_backup_cycle_next_wake();
    else if (name == "backup_runtime")           scenario_backup_runtime();
    else if (name == "backup_runtime_return")    scenario_backup_runtime_return();
    else if (name == "backup_runtime_both_down") scenario_backup_runtime_both_down();
    else if (name == "unknown_command")          scenario_unknown_command();
    else if (name == "wifi_set")                 scenario_wifi_set();
    else if (name == "wifi_set_invalid")         scenario_wifi_set_invalid();
    else if (name == "wifi_set_escaped")         scenario_wifi_set_escaped();
    else if (name == "wifi_switch_request")      scenario_wifi_switch_request();
    else if (name == "wifi_switch_twice")        scenario_wifi_switch_twice();
    else if (name == "wifi_switch_no_backup")    scenario_wifi_switch_no_backup();
    else if (name == "wifi_switch_success")      scenario_wifi_switch_success();
    else if (name == "wifi_switch_bad_wifi")     scenario_wifi_switch_bad_wifi();
    else if (name == "wifi_switch_no_broker")    scenario_wifi_switch_no_broker();
    else if (name == "wifi_switch_after_broker_timeout") scenario_wifi_switch_after_broker_timeout();
    else if (name == "wifi_switch_after_reboot") scenario_wifi_switch_after_reboot();
    else if (name == "wifi_switch_swap_interrupted") scenario_wifi_switch_swap_interrupted();
    else if (name == "no_backup")                scenario_no_backup();
    else if (name == "platform_down_boot")       scenario_platform_down_boot();
    else if (name == "platform_down_cycle")      scenario_platform_down_cycle();
    else if (name == "platform_down_new_image")  scenario_platform_down_new_image();
    else if (name == "kc_down_cached_token")     scenario_kc_down_cached_token();
    else if (name == "platform_stored")          scenario_platform_stored();
    else if (name == "platform_incomplete")      scenario_platform_incomplete();
    else if (name == "platform_request")         scenario_platform_request();
    else if (name == "platform_invalid")         scenario_platform_invalid();
    else if (name == "platform_busy")            scenario_platform_busy();
    else if (name == "platform_busy_wifi")       scenario_platform_busy_wifi();
    else if (name == "platform_busy_unconfirmed") scenario_platform_busy_unconfirmed();
    else if (name == "platform_success")         scenario_platform_success();
    else if (name == "platform_no_keycloak")     scenario_platform_no_keycloak();
    else if (name == "platform_secret_refused")  scenario_platform_secret_refused();
    else if (name == "platform_no_broker")       scenario_platform_no_broker();
    else if (name == "platform_after_no_token")  scenario_platform_after_no_token();
    else if (name == "platform_after_no_broker") scenario_platform_after_no_broker();
    else if (name == "platform_after_reboot")    scenario_platform_after_reboot();
    else if (name == "platform_commit_interrupted") scenario_platform_commit_interrupted();
    else if (name == "platform_no_wifi")         scenario_platform_no_wifi();
    else if (name == "platform_cycle")           scenario_platform_cycle();
    else if (name == "platform_cycle_no_wifi")   scenario_platform_cycle_no_wifi();
    else if (name == "identity_restored")        scenario_identity_restored();
    else if (name == "identity_unreadable")      scenario_identity_unreadable();
    else if (name == "identity_follows_wifi_set") scenario_identity_follows_wifi_set();
    else if (name == "no_wifi_boot")             scenario_no_wifi_boot();
    else if (name == "no_wifi_cycle")            scenario_no_wifi_cycle();
    else if (name == "flash_ring_order")         scenario_flash_ring_order();
    else if (name == "flash_ring_reboot")        scenario_flash_ring_reboot();
    else if (name == "flash_ring_full")          scenario_flash_ring_full();
    else if (name == "flash_ring_power_cut")     scenario_flash_ring_power_cut();
    else if (name == "flash_ring_corrupt")       scenario_flash_ring_corrupt();
    else if (name == "flash_ring_laps")          scenario_flash_ring_laps();
    else if (name == "flash_previous_boot")      scenario_flash_previous_boot();
    else if (name == "flash_cycle_offline")      scenario_flash_cycle_offline();
    else if (name == "flash_cycle_drain")        scenario_flash_cycle_drain();
    else if (name == "update_empty_version")     scenario_update_empty_version();
    else if (name == "update_while_downloading") scenario_update_while_downloading();
    else if (name == "jwt_refresh_gap")          scenario_jwt_refresh_gap();
    else if (name == "token_reused_on_reconnect") scenario_token_reused_on_reconnect();
    else if (name == "http_error_resolved")       scenario_http_error_resolved();
    else if (name == "http_error_from_earlier_boot") scenario_http_error_from_earlier_boot();
    else if (name == "http_error_cycle")          scenario_http_error_cycle();
    else { printf("unknown scenario\n"); return 2; }
#if defined(__SANITIZE_ADDRESS__)
    if (__lsan_do_recoverable_leak_check()) { printf("  FAIL memory leaked\n"); s_failed++; }
#endif
    // The core threads never end: leave without running destructors under them
    fflush(stdout);
    _exit(s_failed ? 1 : 0);
}
