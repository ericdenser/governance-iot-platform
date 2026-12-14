// Runs the core on the PC port, one scenario per process: ./test_core <scenario>

#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <string>
#include <unistd.h>

#include "governance_core.h"
#include "gov_port_posix.h"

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

static void* core_thread(void*) {
    governance_hooks_t hooks = {};
    if (s_app_readings) hooks.read_telemetry = read_telemetry;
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
    for (const auto& p : sim().published) if (p.topic.rfind(topic_prefix, 0) == 0) return true;
    return false;
}

static bool published_containing(const char* topic_prefix, const char* text) {
    for (const auto& p : sim().published)
        if (p.topic.rfind(topic_prefix, 0) == 0 && p.data.find(text) != std::string::npos) return true;
    return false;
}

static bool logged(const char* text) {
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
    start_core(5);
    CHECK(wait_operational(), "reaches OPERATIONAL");
    CHECK(!wait_for([] { return sim().restarts > 0; }, 7000), "stays up past the boot timeout");
    CHECK(logged("boot timeout cancelado"), "logs that the boot timeout was cancelled");
}

// Stuck before OPERATIONAL (no network): the boot timeout still restarts
static void scenario_boot_timeout_stuck() {
    sim().net_up = false;
    provision();
    start_core(2);
    CHECK(wait_for([] { return sim().restarts == 1; }, 5000), "restarts when OPERATIONAL is never reached");
    CHECK(logged("Boot timeout"), "logs why it restarted");
}

static bool watched_and_fed(const char* name, int64_t within_us) {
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
    by = sim().sync_created_by;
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
    else { printf("unknown scenario\n"); return 2; }
    return s_failed ? 1 : 0;
}
