#include "governance_core.h"

#include <stdio.h>
#include <string.h>
#include <atomic>
#include <string>
#include <time.h>
#include <sys/time.h>

#include "gov_rt.h"
#include "AppState.h"
#include "AuthManager.h"
#include "NetManager.h"
#include "WatchdogManager.h"
#include "MqttManager.h"
#include "PayloadManager.h"
#include "OtaManager.h"
#include "CommandProcessor.h"
#include "gov_sensor.h"
#include "TelemetryBuffer.h"

#include "pb_encode.h"
#include "device_status.pb.h"
#include "device_error.pb.h"
#include "device_telemetry.pb.h"

static const char* TAG           = "GOV_CORE";
static const char* NVS_NAMESPACE = "main_store";
static const char* NVS_KEY_HIBERNATION_REASON = "hib_reason";

static const char* HIBERNATION_REASON_LOW_BATTERY = "LOW_BATTERY";
static const char* HIBERNATION_REASON_DEEP_SLEEP = "DEEP_SLEEP";
static const char* HIBERNATION_REASON_TIMEOUT = "TIMEOUT_SLEEP";

#define CFG (gov::config())

// =============================================================================
//  Macros de log contextuais
// =============================================================================
#define SLOG_I(fmt, ...) GLOGI(TAG, "PROCESS -> %s: " fmt, AppState::toString(AppState::get()), ##__VA_ARGS__)
#define SLOG_W(fmt, ...) GLOGW(TAG, "PROCESS -> %s: " fmt, AppState::toString(AppState::get()), ##__VA_ARGS__)
#define SLOG_E(fmt, ...) GLOGE(TAG, "PROCESS -> %s: " fmt, AppState::toString(AppState::get()), ##__VA_ARGS__)

// =============================================================================
//  State compartilhado
// =============================================================================
// Text the main loop may replace while a task is encoding it: readers get a copy
class SharedText {
public:
    void set(const std::string& s) { gov::Lock l(mutex_); text_ = s; }
    std::string get()              { gov::Lock l(mutex_); return text_; }
private:
    std::string text_;
    gov::Mutex  mutex_;
};
static SharedText         g_macAddress;
static std::string        g_deviceId;
static gov_reset_reason_t g_reset_reason;
static SharedText         firmware_version;
static int                crashCount = 0;
static bool               boot_part_changed = false;
static std::atomic<bool>  valid_firmware{false};
static bool               mqtt_started   = false;
static std::string        g_activeSensors;   // populado via hook sensor_discovery()
static governance_hooks_t s_hooks = {};
static gov_config_t       s_config = {};

// set by the publisher after a real publish, used by the deep sleep cycle
static std::atomic<bool>  telemetryPublished{false};
static std::atomic<bool>  s_tasks_started{false};   // sensors discovered and operational tasks running
static bool               s_net_failed = false;      // the last network attempt failed (primary and backup)
enum class Link { NONE, PRIMARY, BACKUP };
static Link               s_link = Link::NONE;       // network of the last connection, main loop only
static bool               s_skip_primary = false;    // the driver just gave up on it: the backup goes first, once
// Deep sleep cycle
static std::atomic<bool>    s_cycle_reading{false};   // this wake's reading went to the buffer
static std::atomic<bool>    s_offline{false};         // no network or platform this wake
static std::atomic<int64_t> s_last_progress_us{0};    // last publish or buffered reading confirmed
static std::atomic<bool>    statusPublished{false};
static std::atomic<bool>  s_platform_trial{false};  // PLATFORM_SET: this boot tries the new address

// Deep sleep cycle and battery hibernation need the port to be able to sleep
static bool can_sleep()        { return gov::port().deep_sleep != nullptr; }
static bool sleep_cycle()      { return CFG.deep_sleep_cycle && can_sleep(); }
static bool battery_guard()    { return CFG.battery_hibernation && can_sleep() && s_hooks.get_battery_mv != nullptr; }

// Earlier than 2024 the clock was never set: it reads 1970 + uptime
#define VALID_CLOCK_MS 1704067200000LL

static int64_t wall_ms() {
    if (gov::port().wall_ms) return gov::port().wall_ms();
    struct timeval tv;
    gettimeofday(&tv, nullptr);
    return (int64_t)tv.tv_sec * 1000 + tv.tv_usec / 1000;
}

// Epoch ms from the device's own clock (RTC, GPS, NTP), or 0 when it has none: the time is never invented
static int64_t clock_ms() {
    int64_t ms = wall_ms();
    return ms >= VALID_CLOCK_MS ? ms : 0;
}

struct MqttMessage {
    char    topic[128];
    uint8_t payload[512];
    size_t  payload_len;
};

// Small fixed queue between the producers (telemetry, status) and the publisher
class MessageQueue {
public:
    bool send(const MqttMessage& m) {
        {
            gov::Lock l(mutex_);
            if (count_ == SIZE) return false;
            items_[(head_ + count_) % SIZE] = m;
            count_++;
        }
        ready_.give();
        return true;
    }
    bool receive(MqttMessage* out, uint32_t timeout_ms) {
        if (!pop(out)) {
            ready_.take(timeout_ms);
            return pop(out);
        }
        return true;
    }
private:
    bool pop(MqttMessage* out) {
        gov::Lock l(mutex_);
        if (count_ == 0) return false;
        *out = items_[head_];
        head_ = (head_ + 1) % SIZE;
        count_--;
        return true;
    }
    static const int SIZE = 10;
    MqttMessage items_[SIZE];
    int head_ = 0, count_ = 0;
    gov::Mutex mutex_;
    gov::Sem   ready_;
};
static MessageQueue g_mqttQueue;

static void clear_ota_running() {
    gov::kv::erase("ota_store", "running_ver");
}

// Grava a particao deste boot e diz se o boot anterior foi em outra.
// Panic seguido de boot em outra particao = rollback do bootloader:
// o crash foi da imagem anterior, nao desta.
static bool boot_partition_changed() {
    const gov_ota_port_t* ota = gov::port().ota;
    char running[24] = "";
    if (ota == nullptr || !ota->running_slot || !ota->running_slot(running, sizeof(running))) return false;

    std::string last = gov::kv::get_str(NVS_NAMESPACE, "boot_part");
    bool changed = !last.empty() && last != running;
    gov::kv::set_str(NVS_NAMESPACE, "boot_part", running);
    return changed;
}

// =============================================================================
//  nanopb helpers
// =============================================================================
static bool encode_string(pb_ostream_t* stream, const pb_field_t* field, void* const* arg) {
    const char* str = (const char*)(*arg);
    if (!str) str = "";
    return pb_encode_tag_for_field(stream, field) &&
           pb_encode_string(stream, (const uint8_t*)str, strlen(str));
}

static void publish_proto_error(const char* topic,
                                const char* device_id,
                                const char* mac,
                                const char* fw_ver,
                                const char* ssid,
                                uint32_t    error_code,
                                const char* error_msg,
                                const char* error_source,
                                bool        resolved,
                                const char* extra = nullptr) {
    uint8_t proto_buf[512] = {};
    DeviceError msg = DeviceError_init_zero;

    msg.device_id.funcs.encode    = encode_string; msg.device_id.arg    = (void*)device_id;
    msg.mac.funcs.encode          = encode_string; msg.mac.arg          = (void*)mac;
    msg.fw_version.funcs.encode   = encode_string; msg.fw_version.arg   = (void*)fw_ver;
    msg.ssid.funcs.encode         = encode_string; msg.ssid.arg         = (void*)ssid;
    msg.error_code                = error_code;
    msg.error_msg.funcs.encode    = encode_string; msg.error_msg.arg    = (void*)error_msg;
    msg.error_source.funcs.encode = encode_string; msg.error_source.arg = (void*)error_source;
    msg.resolved                  = resolved;
    msg.timestamp                 = (uint64_t)(clock_ms() / 1000);
    if (extra) {
        msg.extra.funcs.encode = encode_string; msg.extra.arg = (void*)extra;
    }

    pb_ostream_t os = pb_ostream_from_buffer(proto_buf, sizeof(proto_buf));
    bool encoded = pb_encode(&os, DeviceError_fields, &msg);
    if (!encoded && extra) {
        // details nao couberam no buffer: publica sem eles pra nao perder o erro
        GLOGW(TAG, "DeviceError excedeu %u bytes, publicando sem details", (unsigned)sizeof(proto_buf));
        msg.extra.funcs.encode = nullptr;
        os = pb_ostream_from_buffer(proto_buf, sizeof(proto_buf));
        encoded = pb_encode(&os, DeviceError_fields, &msg);
    }
    if (!encoded) {
        GLOGE(TAG, "pb_encode DeviceError falhou: %s", PB_GET_ERROR(&os));
        return;
    }
    MqttManager::publish(proto_buf, os.bytes_written, topic, 1);
}

static void publish_proto_status(const char* topic,
                                 const char* mac,
                                 const char* fw_ver,
                                 const char* ssid,
                                 uint32_t state,
                                 const char* detail = nullptr) {
    uint8_t proto_buf[384] = {};   // rollback detail (sha + reason) plus a 32-char SSID
    DeviceStatus msg = DeviceStatus_init_zero;

    msg.mac.funcs.encode          = encode_string; msg.mac.arg          = (void*)mac;
    msg.fw_version.funcs.encode   = encode_string; msg.fw_version.arg   = (void*)fw_ver;
    msg.ssid.funcs.encode         = encode_string; msg.ssid.arg         = (void*)ssid;
    msg.state                     = state;
    msg.timestamp                 = (uint64_t)(clock_ms() / 1000);
    if (detail) {
        msg.detail.funcs.encode = encode_string; msg.detail.arg = (void*)detail;
    }

    pb_ostream_t os = pb_ostream_from_buffer(proto_buf, sizeof(proto_buf));
    if (!pb_encode(&os, DeviceStatus_fields, &msg)) {
        GLOGE(TAG, "pb_encode falhou: %s", PB_GET_ERROR(&os));
        return;
    }
    // QoS 1: so eventos pontuais passam aqui (o status periodico vai pelo mqtt_publisher_task)
    MqttManager::publish(proto_buf, os.bytes_written, topic, 1);
}


// Persiste motivo do ultimo deep_sleep, lido no boot seguinte
static void set_hibernation_reason(const char* reason) {
    if (reason == nullptr) gov::kv::erase(NVS_NAMESPACE, NVS_KEY_HIBERNATION_REASON);
    else                   gov::kv::set_str(NVS_NAMESPACE, NVS_KEY_HIBERNATION_REASON, reason);
}

// Only called when the port can sleep
static void enter_deep_sleep(uint64_t wake_interval_s, const char* reason) {
    SLOG_W("Preparando deep sleep por %llus (motivo: %s)", (unsigned long long)wake_interval_s, reason);

    MqttManager::destroy();
    gov::sleep_ms(2000);
    NetManager::stop();

    set_hibernation_reason(reason);
    // slept before the new address could be tried (no network): the next wake tries it
    if (s_platform_trial) gov::kv::set_int("crypto_store", "plat_switch", GOV_PLATFORM_REQUESTED);

    gov::sleep_ms(2000);
    gov::port().deep_sleep(wake_interval_s);
}

// =============================================================================
//  Hibernação por bateria (config battery_hibernation)
// =============================================================================
// Publica status CRITICAL_BATTERY e entra em deep_sleep.
static void enter_low_battery_deep_sleep(uint32_t battery_mv) {
    SLOG_W("Bateria crítica (%lu mV) - publicando CRITICAL_BATTERY e hibernando por %us",
        (unsigned long)battery_mv, (unsigned)CFG.battery_wake_interval_s);

    std::string ssid = NetManager::getSSID();
    char detail[48];
    snprintf(detail, sizeof(detail), "{\"battery_mv\":%lu}", (unsigned long)battery_mv);

    std::string topic = "status/" + g_deviceId;
    publish_proto_status(topic.c_str(),
                        g_macAddress.get().c_str(),
                        firmware_version.get().c_str(),
                        ssid.c_str(),
                        (uint32_t)DeviceState::CRITICAL_BATTERY,
                        detail);

    gov::sleep_ms(3000);

    enter_deep_sleep(CFG.battery_wake_interval_s, HIBERNATION_REASON_LOW_BATTERY);
}

// Woke from a low battery sleep: goes back to sleep unless the battery recovered
static void check_wake_from_low_battery() {
    if (!gov::port().woke_from_timer || !gov::port().woke_from_timer()) return;
    if (gov::kv::get_str(NVS_NAMESPACE, NVS_KEY_HIBERNATION_REASON) != HIBERNATION_REASON_LOW_BATTERY) return;

    uint32_t mv = s_hooks.get_battery_mv();

    // mv == 0 = leitura indisponivel: sem confirmar a recuperacao, o seguro e continuar dormindo
    if (mv == 0) {
        SLOG_W("Wake: leitura de bateria indisponivel (0 mV) - dormindo mais %us por seguranca",
               (unsigned)CFG.battery_wake_interval_s);
        enter_deep_sleep(CFG.battery_wake_interval_s, HIBERNATION_REASON_LOW_BATTERY);
        return;
    }

    const uint32_t threshold = CFG.battery_critical_mv + CFG.battery_hysteresis_mv;

    if (mv < threshold) {
        SLOG_W("Wake: bateria %lu mV ainda < %lu mV (critical + hysteresis) — dormindo mais %us",
            (unsigned long)mv, (unsigned long)threshold, (unsigned)CFG.battery_wake_interval_s);
        enter_deep_sleep(CFG.battery_wake_interval_s, HIBERNATION_REASON_LOW_BATTERY);
        return;
    }

    SLOG_I("Wake: bateria recuperou (%lu mV >= %lu mV) — retomando boot normal",
        (unsigned long)mv, (unsigned long)threshold);
    set_hibernation_reason(nullptr);
}

// =============================================================================
//  Tasks operacionais
// =============================================================================

static bool telemetry_collect_now() {
    if (AppState::is(DeviceState::OPERATIONAL)) return true;
    if (!CFG.telemetry_buffer) return false;
    // keeps sampling through connection errors so the buffer can fill
    DeviceState s = AppState::get();
    return s != DeviceState::OTA_FOUND && s != DeviceState::OTA_DOWNLOADING && s != DeviceState::REBOOTING;
}

static bool has_reading(const sensor_reading_t* r, int n, const char* key) {
    for (int i = 0; i < n; i++) if (strcmp(r[i].key, key) == 0) return true;
    return false;
}

// Reported by every hardware that can, with or without sensor plugins; a plugin or app value wins
static int add_platform_metrics(sensor_reading_t* readings, int n) {
    int rssi = NetManager::info().rssi;
    if (n < GOVERNANCE_MAX_READINGS && rssi != 0 && !has_reading(readings, n, "rssi")) {
        snprintf(readings[n].key, sizeof(readings[n].key), "rssi");
        readings[n].value = (float)rssi;
        n++;
    }
    float temp_c;
    if (n < GOVERNANCE_MAX_READINGS && gov::port().read_temp_c != nullptr
            && gov::port().read_temp_c(&temp_c) && !has_reading(readings, n, "temp_c")) {
        snprintf(readings[n].key, sizeof(readings[n].key), "temp_c");
        readings[n].value = temp_c;
        n++;
    }
    return n;
}

static void telemetry_task(void* /*pvParameters*/) {
    
    WatchdogManager::addToCurrentTask();
    while (true) {
        WatchdogManager::reset();
        if (!telemetry_collect_now()) {
            gov::sleep_ms(1000);
            continue;
        }

        if (sleep_cycle() && (telemetryPublished || s_cycle_reading)) { gov::sleep_ms(5000); continue; }

        // big buffers stay off the stack (single instance task): a log on top of them overflowed 4 KB
        static sensor_reading_t readings[GOVERNANCE_MAX_READINGS];
        static MqttMessage      msg;
        static DeviceTelemetry  proto;
        memset(readings, 0, sizeof(readings));
        int n = 0;
        if (gov_sensor_count() > 0) {
            n = gov_sensors_collect(readings, GOVERNANCE_MAX_READINGS);
        }
        // extra readings from the app, after the plugins
        if (s_hooks.read_telemetry != nullptr) {
            int extra = s_hooks.read_telemetry(readings + n, GOVERNANCE_MAX_READINGS - n);
            if (extra > 0) n += extra;
        }
        n = add_platform_metrics(readings, n);
        if (n <= 0) {
            telemetryPublished = true;
            gov::sleep_ms(CFG.telemetry_interval_ms);
            continue;
        }
        if (n > GOVERNANCE_MAX_READINGS) n = GOVERNANCE_MAX_READINGS;

        if (battery_guard()) {
            static int s_low_battery_streak = 0;
            uint32_t mv = s_hooks.get_battery_mv();

            // mv == 0 = leitura invalida (hook devolve 0). Nao conta pro streak.
            if (mv > 0 && mv < CFG.battery_critical_mv) {
                int streak = ++s_low_battery_streak;

                // a deep sleep cycle resets the static on every wake: keep the streak in storage
                if (sleep_cycle()) {
                    streak = gov::kv::get_int(NVS_NAMESPACE, "low_bat_streak", 0) + 1;
                    gov::kv::set_int(NVS_NAMESPACE, "low_bat_streak", streak);
                }

                SLOG_W("Bateria %lu mV < %u mV (streak %d/%d)",
                    (unsigned long)mv, (unsigned)CFG.battery_critical_mv,
                    streak, CFG.battery_critical_streak);

                if (streak >= CFG.battery_critical_streak) {
                    enter_low_battery_deep_sleep(mv);
                }
            } else {
                s_low_battery_streak = 0;
                if (sleep_cycle()) gov::kv::erase(NVS_NAMESPACE, "low_bat_streak");
            }
        }

        msg = {};
        snprintf(msg.topic, sizeof(msg.topic), "telemetry/%s", g_deviceId.c_str());

        proto = DeviceTelemetry_init_zero;
        proto.device_id.funcs.encode = encode_string;
        proto.device_id.arg          = (void*)g_deviceId.c_str();
        int64_t taken_ms             = clock_ms();
        int64_t taken_us             = gov::now_us();
        proto.timestamp              = (uint64_t)(taken_ms / 1000);
        proto.timestamp_ms           = (uint64_t)taken_ms;

        for (int i = 0; i < n; ++i) {
            strncpy(proto.readings[i].key, readings[i].key, SENSOR_KEY_MAX_SIZE - 1);
            proto.readings[i].value = readings[i].value;
        }
        proto.readings_count = (pb_size_t)n;

        pb_ostream_t os = pb_ostream_from_buffer(msg.payload, sizeof(msg.payload));
        if (pb_encode(&os, DeviceTelemetry_fields, &proto)) {
            msg.payload_len = os.bytes_written;
            if (CFG.telemetry_buffer) {
                TelemetryBuffer::push(msg.payload, msg.payload_len, taken_us, taken_ms != 0);
                if (sleep_cycle()) s_cycle_reading = true;
                if (!MqttManager::isConnected()) {
                    SLOG_W("MQTT fora: leitura guardada (%u no buffer)", (unsigned)TelemetryBuffer::count());
                }
            } else {
                // telemetryPublished is set by the publisher after the real publish
                g_mqttQueue.send(msg);
            }
        } else {
            GLOGE(TAG, "pb_encode DeviceTelemetry falhou: %s", PB_GET_ERROR(&os));
        }

        gov::sleep_ms(CFG.telemetry_interval_ms);
    }
}

static void status_task(void* /*pvParameters*/) {
    WatchdogManager::addToCurrentTask();
    while (true) {
        WatchdogManager::reset();
        if (!AppState::is(DeviceState::OPERATIONAL)) {
            gov::sleep_ms(1000);
            continue;
        }

        if (sleep_cycle() && statusPublished) { gov::sleep_ms(5000); continue; }

        static MqttMessage  msg;   // off the stack, like in telemetry_task
        static DeviceStatus proto;
        static char         sensors[GOV_SENSOR_MAX * 25];
        msg = {};
        snprintf(msg.topic, sizeof(msg.topic), "status/%s", g_deviceId.c_str());
        std::string ssid = NetManager::getSSID();
        std::string mac = g_macAddress.get(), version = firmware_version.get();

        proto = DeviceStatus_init_zero;
        proto.mac.funcs.encode        = encode_string; proto.mac.arg        = (void*)mac.c_str();
        proto.fw_version.funcs.encode = encode_string; proto.fw_version.arg = (void*)version.c_str();
        proto.ssid.funcs.encode       = encode_string; proto.ssid.arg       = (void*)ssid.c_str();
        proto.state                   = (uint32_t)AppState::get();
        proto.timestamp               = (uint64_t)(clock_ms() / 1000);
        // current list: plugins can be plugged/unplugged while running
        sensors[0] = '\0';
        if (gov_sensor_count() > 0) gov_sensors_active_csv(sensors, sizeof(sensors));
        else                        snprintf(sensors, sizeof(sensors), "%s", g_activeSensors.c_str());
        if (sensors[0] != '\0') {
            proto.active_sensors.funcs.encode = encode_string;
            proto.active_sensors.arg          = (void*)sensors;
        }

        pb_ostream_t os = pb_ostream_from_buffer(msg.payload, sizeof(msg.payload));
        if (pb_encode(&os, DeviceStatus_fields, &proto)) {
            msg.payload_len = os.bytes_written;
            g_mqttQueue.send(msg);
        } else {
            GLOGE(TAG, "pb_encode DeviceStatus falhou: %s", PB_GET_ERROR(&os));
        }

        // in 1 s steps: the interval can be longer than the watchdog timeout
        for (uint32_t slept = 0; slept < CFG.status_interval_ms; slept += 1000) {
            gov::sleep_ms(CFG.status_interval_ms - slept < 1000 ? CFG.status_interval_ms - slept : 1000);
            WatchdogManager::reset();
        }
    }
}

// Deep sleep cycle: sleeps once this wake's work is done, or kept (offline), or stuck
static void end_cycle_if_done() {
    // the new platform address gets its whole timeout, as long as there is a network to try it on
    if (s_platform_trial && NetManager::isConnected()) {
        s_last_progress_us = gov::now_us();
        return;
    }
    // with the buffer, the reading goes through it: done when it is empty
    bool sent_all = CFG.telemetry_buffer
        ? s_cycle_reading && statusPublished && TelemetryBuffer::count() == 0
        : telemetryPublished && statusPublished;
    if (sent_all) {
        SLOG_I("Ciclo completo (telemetria e status enviados) — dormindo por %us",
               (unsigned)CFG.deep_sleep_wake_interval_s);
        gov::sleep_ms(5000);
        enter_deep_sleep(CFG.deep_sleep_wake_interval_s, HIBERNATION_REASON_DEEP_SLEEP);
    }
    // a reading kept only in RAM would not survive the sleep: no point waiting for it
    if (s_offline && (s_cycle_reading || !TelemetryBuffer::persistent())) {
        SLOG_W("Sem conexao: %s — dormindo por %us",
               s_cycle_reading && TelemetryBuffer::persistent() ? "leitura guardada na flash" : "leitura perdida",
               (unsigned)CFG.deep_sleep_wake_interval_s);
        enter_deep_sleep(CFG.deep_sleep_wake_interval_s, HIBERNATION_REASON_DEEP_SLEEP);
    }
    if (gov::now_us() - s_last_progress_us > (int64_t)CFG.deep_sleep_stall_s * 1000000) {
        SLOG_W("Ciclo sem progresso ha %us — dormindo", (unsigned)CFG.deep_sleep_stall_s);
        enter_deep_sleep(CFG.deep_sleep_wake_interval_s, HIBERNATION_REASON_TIMEOUT);
    }
}

static void mqtt_publisher_task(void* /*pvParameters*/) {
    static MqttMessage msg;
    WatchdogManager::addToCurrentTask();
    s_last_progress_us = gov::now_us();
    size_t kept = TelemetryBuffer::count();
    while (true) {
        WatchdogManager::reset();
        bool received = g_mqttQueue.receive(&msg, 1000);

        if (received && AppState::is(DeviceState::OPERATIONAL) && MqttManager::isConnected()) {
            MqttManager::publish(msg.payload, msg.payload_len, msg.topic);
            s_last_progress_us = gov::now_us();

            if (strncmp(msg.topic, "telemetry/", 10) == 0) telemetryPublished = true;
            else if (strncmp(msg.topic, "status/", 7) == 0) statusPublished = true;
        }

        if (sleep_cycle()) {
            size_t now_kept = TelemetryBuffer::count();
            if (now_kept < kept) s_last_progress_us = gov::now_us();
            kept = now_kept;
            end_cycle_if_done();
        }
    }
}

// =============================================================================
//  Handlers da state machine
// =============================================================================

static void sync_identity() {
    const gov_identity_io_t* io = gov::port().identity;
    if (io && !gov_identity_sync(io)) SLOG_W("Copia da identidade nao atualizada.");
}

// Opens the store; an unreadable one is only erased when the identity can come back from the copy
static bool open_store() {
    const gov_identity_io_t* io = gov::port().identity;
    gov_identity_result_t r = io ? gov_identity_open(io)
                                 : gov::port().kv_init() ? GOV_IDENTITY_MAIN : GOV_IDENTITY_UNREADABLE;
    if (r == GOV_IDENTITY_UNREADABLE) {
        // nothing to run on: a restart gives an unconfirmed image its rollback, and nothing was erased
        SLOG_E("Armazenamento ilegivel e sem copia da identidade: nada foi apagado, reiniciando em 30s.");
        for (int i = 0; i < 30; i++) { gov::sleep_ms(1000); WatchdogManager::reset(); }
        gov::port().restart();
        return false;
    }
    AppState::loadPersistedErrors();
    if (r == GOV_IDENTITY_RESTORED) {
        AppState::setError(ErrorCode::IDENTITY_RESTORED,
                           "Identidade restaurada da copia: o armazenamento principal estava ilegivel ou incompleto",
                           {TAG, "open_store"});
    } else {
        AppState::resolveError(ErrorCode::IDENTITY_RESTORED);
    }
    return true;
}

static gov_platform_t s_platform;               // address in use when it does not come from the build
static int64_t        s_trial_since_us = 0;     // running time of the attempt, only with a network

static void use_platform(bool candidate) {
    if (!gov_platform_load(gov::port().kv_get_str, candidate, &s_platform)) return;
    s_config.mqtt_broker_uri = s_platform.mqtt_uri;
    s_config.keycloak_url    = s_platform.keycloak_url;
    s_config.keycloak_realm  = s_platform.realm;
    SLOG_I("Plataforma gravada: %s | %s | %s", s_platform.mqtt_uri, s_platform.keycloak_url, s_platform.realm);
}

static void drop_candidate() {
    for (const char* key : {"plat_switch", "plat2_mqtt", "plat2_kc", "plat2_realm"}) gov::kv::erase("crypto_store", key);
}

// The candidate becomes the address in use; a restart halfway repeats this
static void commit_platform() {
    gov_platform_t p;
    if (gov_platform_load(gov::port().kv_get_str, true, &p)) {
        gov::kv::set_str("crypto_store", "plat_mqtt",  p.mqtt_uri);
        gov::kv::set_str("crypto_store", "plat_kc",    p.keycloak_url);
        gov::kv::set_str("crypto_store", "plat_realm", p.realm);
    }
    drop_candidate();
}

// Which platform this boot talks to, before anything connects
static void load_platform() {
    int32_t stage = gov::kv::get_int("crypto_store", "plat_switch", GOV_PLATFORM_IDLE);
    if (stage == GOV_PLATFORM_REQUESTED) {
        gov::kv::set_int("crypto_store", "plat_switch", GOV_PLATFORM_TRYING);
        s_platform_trial = true;
        use_platform(true);
        AuthManager::invalidateCache();         // a token of the old platform proves nothing about the new one
        return;
    }
    if (stage == GOV_PLATFORM_COMMITTING) {
        commit_platform();
    } else if (stage != GOV_PLATFORM_IDLE) {
        const char* reason = stage == GOV_PLATFORM_NO_TOKEN ? "token" : stage == GOV_PLATFORM_NO_BROKER ? "broker" : "reboot";
        std::string uri = gov::kv::get_str("crypto_store", "plat2_mqtt");
        drop_candidate();
        AuthManager::invalidateCache();
        gov::kv::set_int("command_store", "commandNotified", 1);
        SLOG_E("Troca para a plataforma [%s] falhou (%s), voltando para a anterior", uri.c_str(), reason);
        AppState::setError(ErrorCode::PLATFORM_SET_FAILED,
                           "Troca para a plataforma " + uri + " falhou",
                           {TAG, "load_platform"},
                           {{"mqtt_uri", uri}, {"reason", reason}});
    }
    use_platform(false);
}

// Restarts when the new address never gave a token and a broker connection; the next boot goes back
static void check_platform_timeout() {
    if (!s_platform_trial || MqttManager::isConnected()) return;
    // without a network the address was not tried yet
    if (!NetManager::isConnected()) { s_trial_since_us = 0; return; }
    int64_t now = gov::now_us();
    if (s_trial_since_us == 0) s_trial_since_us = now;
    uint32_t timeout_s = CFG.platform_switch_timeout_s ? CFG.platform_switch_timeout_s : 120;
    if (now - s_trial_since_us < (int64_t)timeout_s * 1000000) return;
    bool no_token = MqttManager::waitingToken();
    SLOG_E("Plataforma nova sem %s em %us, reiniciando para voltar à anterior", no_token ? "token" : "broker", (unsigned)timeout_s);
    gov::kv::set_int("crypto_store", "plat_switch", no_token ? GOV_PLATFORM_NO_TOKEN : GOV_PLATFORM_NO_BROKER);
    gov::port().restart();
}

static void handle_nvs_init() {
    SLOG_I("Inicializando armazenamento persistente...");
    if (!open_store()) return;
    SLOG_I("Armazenamento inicializado com sucesso.");
    boot_part_changed = boot_partition_changed();
    load_platform();

    firmware_version.set(gov::kv::get_str(NVS_NAMESPACE, "fw_version"));
    std::string saved_ssid  = gov::kv::get_str("crypto_store", "wifi_ssid");
    std::string saved_token = gov::kv::get_str("crypto_store", "prov_token");
    g_deviceId              = gov::kv::get_str("crypto_store", "device_id");

    bool hasWifi       = !saved_ssid.empty();
    bool hasToken      = !saved_token.empty();
    bool isProvisioned = AuthManager::isProvisioned();
    bool hasDeviceId   = !g_deviceId.empty();

    SLOG_I("Diagnóstico NVS — WiFi:%s | Token:%s | KC Credential:%s | DeviceId:%s | Version:%s",
           hasWifi ? "SIM" : "NÃO", hasToken ? "SIM" : "NÃO",
           isProvisioned ? "SIM" : "NÃO", hasDeviceId ? "SIM" : "NÃO",
           firmware_version.get().c_str());

    if (!hasDeviceId) {
        SLOG_E("Device_ID nao encontrado na NVS.");
        AppState::setError(ErrorCode::DEVICE_ID_MISSING, "device_id ausente na NVS", {TAG, "handle_nvs_init"});
        return;
    }
    if (!hasWifi) {
        AppState::setError(ErrorCode::WIFI_CREDENTIALS_MISSING, "WiFi credentials ausente na NVS", {TAG, "handle_nvs_init"});
        return;
    }
    if (!isProvisioned) {
        AppState::setError(ErrorCode::CERT_MISSING, "Keycloak credentials ausente na NVS", {TAG, "handle_nvs_init"});
        return;
    }
    if (firmware_version.get().empty()) {
        AppState::setError(ErrorCode::FIRMWARE_VERSION_MISSING, "Firmware Version not found in NVS", {TAG, "handle_nvs_init"});
        return;
    }

    sync_identity();
    SLOG_I(">>>>>>>>>>>>> FIRMWARE VERSION [v%s] <<<<<<<<<<<<<<<", firmware_version.get().c_str());
    AppState::transition(DeviceState::WIFI_CONNECTING, {TAG, "handle_nvs_init"});
}

// One network attempt with the core's retry budget
static bool connect_slot(const std::string& ssid, const std::string& pass) {
    SLOG_I("Tentando conectar à rede: [%s] (máx %d tentativas)", ssid.c_str(), CFG.max_net_retries);
    return NetManager::connect(ssid.c_str(), pass.c_str(), CFG.max_net_retries, WatchdogManager::reset);
}

// Network is up: on the primary (or a switch target) the backup warning is over
static void after_wifi_connected(bool onPrimary) {
    gov_net_info_t net = NetManager::info();
    g_macAddress.set(net.mac);
    SLOG_I("Rede conectada. IP:%s | MAC:%s | SSID:%s | RSSI:%d dBm", net.ip, net.mac, net.ssid, net.rssi);
    s_net_failed = false;
    s_link       = onPrimary ? Link::PRIMARY : Link::BACKUP;

    AppState::resolveError(ErrorCode::WIFI_TIMEOUT);
    if (onPrimary) AppState::resolveError(ErrorCode::WIFI_ON_BACKUP);

    // reconexao apos queda: cliente MQTT ja existe e reconecta sozinho, handle_error drena a fila
    if (mqtt_started) {
        AppState::transition(DeviceState::ERROR, {TAG, "handle_wifi_connecting"});
        return;
    }

    AppState::transition(DeviceState::TIME_SYNC, {TAG, "handle_wifi_connecting"});
}

// crypto_store/wifi_switch: 1 requested, 2 trying the backup, 3 backup never reached the broker, 4 swapping
enum : int32_t { SWITCH_NONE = 0, SWITCH_REQUESTED = 1, SWITCH_TRYING = 2, SWITCH_NO_BROKER = 3, SWITCH_SWAPPING = 4 };
static int64_t s_switch_started_us = 0;

static int32_t wifi_switch_stage() { return gov::kv::get_int("crypto_store", "wifi_switch", SWITCH_NONE); }

// Backup becomes the primary; the old primary is staged first so a restart halfway can finish the swap
static void finish_swap() {
    std::string oldSsid = gov::kv::get_str("crypto_store", "wifi_old_ssid");
    std::string oldPass = gov::kv::get_str("crypto_store", "wifi_old_pass");
    if (gov::kv::get_str("crypto_store", "wifi_ssid") == oldSsid &&
        gov::kv::get_str("crypto_store", "wifi_pass") == oldPass) {
        gov::kv::set_str("crypto_store", "wifi_ssid", gov::kv::get_str("crypto_store", "wifi2_ssid").c_str());
        gov::kv::set_str("crypto_store", "wifi_pass", gov::kv::get_str("crypto_store", "wifi2_pass").c_str());
    }
    gov::kv::set_str("crypto_store", "wifi2_ssid", oldSsid.c_str());
    gov::kv::set_str("crypto_store", "wifi2_pass", oldPass.c_str());
    gov::kv::erase("crypto_store", "wifi_old_ssid");
    gov::kv::erase("crypto_store", "wifi_old_pass");
    gov::kv::erase("crypto_store", "wifi_switch");
}

static void swap_networks() {
    gov::kv::set_str("crypto_store", "wifi_old_ssid", gov::kv::get_str("crypto_store", "wifi_ssid").c_str());
    gov::kv::set_str("crypto_store", "wifi_old_pass", gov::kv::get_str("crypto_store", "wifi_pass").c_str());
    gov::kv::set_int("crypto_store", "wifi_switch", SWITCH_SWAPPING);
    finish_swap();
}

// The switch failed: both networks stay as they were and the command is reported failed, not completed
static void switch_failed(const std::string& backup, const char* reason) {
    gov::kv::erase("crypto_store", "wifi_switch");
    gov::kv::set_int("command_store", "commandNotified", 1);
    SLOG_E("Troca para a rede [%s] falhou (%s), voltando para a anterior", backup.c_str(), reason);
    AppState::setError(ErrorCode::WIFI_SWITCH_FAILED,
                       "Troca para a rede " + backup + " falhou",
                       {TAG, "handle_wifi_connecting"},
                       {{"ssid", backup}, {"reason", reason}});
}

// Restarts when the new network never reaches the broker; the next boot goes back
static void check_switch_timeout() {
    if (s_switch_started_us == 0 || MqttManager::isConnected()) return;
    // 0 (a config built without gov_config_defaults) would give up at once
    uint32_t timeout_s = CFG.wifi_switch_broker_timeout_s ? CFG.wifi_switch_broker_timeout_s : 60;
    if (gov::port().now_us() - s_switch_started_us < (int64_t)timeout_s * 1000000) return;
    SLOG_E("Rede nova sem acesso ao broker em %us, reiniciando para voltar à anterior", (unsigned)timeout_s);
    s_switch_started_us = 0;
    gov::kv::set_int("crypto_store", "wifi_switch", SWITCH_NO_BROKER);
    gov::port().restart();
}

// Link lost while running: the other network at once, without waiting for the broker retries
static void check_link_lost() {
    if (s_link == Link::NONE || !s_tasks_started || sleep_cycle() || s_switch_started_us != 0) return;
    if (!AppState::is(DeviceState::OPERATIONAL) && !AppState::is(DeviceState::ERROR)) return;
    if (!NetManager::gaveUp() || gov::kv::get_str("crypto_store", "wifi2_ssid").empty()) return;
    s_skip_primary = s_link == Link::PRIMARY;
    SLOG_W("Rede perdida: indo para a %s", s_skip_primary ? "reserva" : "principal");
    AppState::transition(DeviceState::WIFI_CONNECTING, {TAG, "check_link_lost"});
}

static void handle_wifi_connecting() {
    bool skipPrimary = s_skip_primary;
    s_skip_primary   = false;
    s_link           = Link::NONE;
    std::string primary = gov::kv::get_str("crypto_store", "wifi_ssid");
    std::string backup  = gov::kv::get_str("crypto_store", "wifi2_ssid");

    int32_t stage = wifi_switch_stage();
    if (stage == SWITCH_SWAPPING) {
        finish_swap();
        primary = gov::kv::get_str("crypto_store", "wifi_ssid");
        backup  = gov::kv::get_str("crypto_store", "wifi2_ssid");
    } else if (stage == SWITCH_REQUESTED) {
        gov::kv::set_int("crypto_store", "wifi_switch", SWITCH_TRYING);
        if (connect_slot(backup, gov::kv::get_str("crypto_store", "wifi2_pass"))) {
            s_switch_started_us = gov::port().now_us();
            after_wifi_connected(true);
            return;
        }
        switch_failed(backup, "wifi");
    } else if (stage == SWITCH_TRYING) {
        switch_failed(backup, "reboot");
    } else if (stage == SWITCH_NO_BROKER) {
        switch_failed(backup, "broker");
    }

    bool onPrimary = !skipPrimary && connect_slot(primary, gov::kv::get_str("crypto_store", "wifi_pass"));
    if (!onPrimary) {
        std::string reason = NetManager::failReason();
        if (!skipPrimary) SLOG_E("Timeout ao conectar em [%s]", primary.c_str());
        // the primary failed every retry: the backup network, if one is stored
        if (backup.empty() || !connect_slot(backup, gov::kv::get_str("crypto_store", "wifi2_pass"))) {
            s_net_failed = true;
            AppState::setError(ErrorCode::WIFI_TIMEOUT,
                               "Não foi possível conectar em " + primary,
                               {TAG, "handle_wifi_connecting"},
                               {
                                   {"failed_ssid", primary},
                                   {"reason", reason},
                               });
            return;
        }
        SLOG_W("Rodando na rede reserva [%s]", backup.c_str());
        AppState::setError(ErrorCode::WIFI_ON_BACKUP,
                           "Rodando na rede reserva " + backup,
                           {TAG, "handle_wifi_connecting"},
                           {
                               {"primary_ssid", primary},
                               {"reason", reason},
                           });
    }

    after_wifi_connected(onPrimary);
}

static void log_utc(const char* what, time_t epoch) {
    struct tm ti;
    gmtime_r(&epoch, &ti);
    SLOG_I("%s: %04d-%02d-%02d %02d:%02d:%02d UTC", what,
           ti.tm_year + 1900, ti.tm_mon + 1, ti.tm_mday, ti.tm_hour, ti.tm_min, ti.tm_sec);
}

// Wall clock from the app hooks (RTC, GPS...), then NTP when the port has it
static void handle_time_sync() {
    SLOG_I("Sincronizando horário...");

    bool synced    = false;
    bool can_set   = gov::port().set_time != nullptr;
    if (!can_set) SLOG_W("Hardware sem ajuste de relogio: fontes de hora do app sao ignoradas.");

    // ---- 1. Fonte primária: RTC persistente ----
    if (can_set && s_hooks.get_persisted_time != nullptr) {
        time_t epoch = s_hooks.get_persisted_time();
        if (epoch > 0) {
            gov::port().set_time((int64_t)epoch);
            log_utc("Horário restaurado do RTC persistente", epoch);
            synced = true;
        } else {
            SLOG_W("RTC persistente sem hora válida.");
        }
    }

    // ---- 2. Boot counter (decide refresh periódico) ----
    int32_t boot_count = gov::kv::get_int(NVS_NAMESPACE, "boot_count", 0) + 1;
    gov::kv::set_int(NVS_NAMESPACE, "boot_count", boot_count);
    bool refresh_due = (CFG.time_refresh_every_n_boots > 0) &&
                       (boot_count % CFG.time_refresh_every_n_boots == 0);

    // ---- 3. Fonte externa: se não tem RTC OU refresh periódico ----
    if (can_set && s_hooks.get_external_time != nullptr && (!synced || refresh_due)) {
        if (refresh_due && synced) {
            SLOG_I("Boot #%ld — ciclo de refresh da fonte externa.", (long)boot_count);
        }
        uint32_t timeout_ms = CFG.external_time_timeout_ms;
        SLOG_I("Aguardando hora de fonte externa (timeout %lums)...", (unsigned long)timeout_ms);
        time_t epoch = s_hooks.get_external_time(timeout_ms);
        if (epoch > 0) {
            gov::port().set_time((int64_t)epoch);
            log_utc("Horário obtido da fonte externa", epoch);
            synced = true;

            // Persiste no RTC pra sobreviver reboots
            if (s_hooks.persist_time != nullptr) {
                s_hooks.persist_time(epoch);
                SLOG_I("Hora gravada no RTC persistente.");
            }
        } else {
            SLOG_W("Fonte externa sem hora (timeout ou falha).");
        }
    }

    // ---- 4. NTP: ultimo recurso ----
    if (!synced && gov::port().ntp_sync != nullptr) {
        SLOG_I("Aguardando NTP [%s]...", CFG.ntp_server);
        if (gov::port().ntp_sync(CFG.ntp_server, 6000, WatchdogManager::reset)) {
            time_t epoch = time(nullptr);
            SLOG_I("Horário obtido via NTP (epoch %lld).", (long long)epoch);
            synced = true;
            if (s_hooks.persist_time != nullptr) {
                s_hooks.persist_time(epoch);
            }
        }
    }

    if (!synced) {
        SLOG_W("Nenhuma fonte de tempo disponível. Continuando sem sincronização.");
    }

    AppState::transition(DeviceState::MQTT_INIT, {TAG, "handle_time_sync"});
}

static void start_operational_tasks();

static void handle_sensor_discovery() {
    // already found while offline: hot-plug keeps the list current
    if (s_tasks_started) {
        AppState::transition(DeviceState::OPERATIONAL, {TAG, "handle_sensor_discovery"});
        return;
    }
    SLOG_I("Iniciando descoberta de sensores...");

    if (gov_sensor_count() > 0) {
        g_activeSensors = gov_sensors_discover();
    } else if (s_hooks.sensor_discovery != nullptr) {
        const char* csv = s_hooks.sensor_discovery();
        g_activeSensors = (csv != nullptr) ? csv : "";
    } else {
        g_activeSensors.clear();
    }

    SLOG_I("Sensores ativos: [%s]", g_activeSensors.empty() ? "(nenhum)" : g_activeSensors.c_str());
    start_operational_tasks();
    AppState::transition(DeviceState::OPERATIONAL, {TAG, "handle_sensor_discovery"});
}

static void handle_mqtt_connecting() {
    MqttManager::setCallback([](const std::string& topic, const std::string& payload) {
        GLOGI(TAG, "MQTT recv topic=%s (%u bytes)", topic.c_str(), (unsigned)payload.size());
        bool success = CommandProcessor::manage(payload);
        if (!success) SLOG_E("Command Processor falhou.");
    });

    // transita antes do start: o CONNECTED pode chegar antes desta funcao terminar
    AppState::transition(DeviceState::MQTT_WAITING_CONNECT, {TAG, "handle_mqtt_connecting"});
    MqttManager::init_mqtt();
    mqtt_started = true;
}

// COMMAND_COMPLETE for the remembered command (after its restart, or right away for one that needs none)
static void publish_command_complete() {
    std::string commandName = gov::kv::get_str("command_store", "lastCommand");
    char topic[128];
    snprintf(topic, sizeof(topic), "status/%s", g_deviceId.c_str());
    std::string ssid = NetManager::getSSID();

    char detail[96];
    snprintf(detail, sizeof(detail), "{\"command\":\"%s\"}", commandName.c_str());
    SLOG_I("Notificando comando concluído [%s].", commandName.c_str());
    AppState::transition(DeviceState::COMMAND_COMPLETE, {TAG, "publish_command_complete"});

    publish_proto_status(topic, g_macAddress.get().c_str(), firmware_version.get().c_str(),
                         ssid.c_str(), (uint32_t)AppState::get(), detail);

    gov::kv::set_int("command_store", "commandNotified", 1);
}

static void handle_boot_audit() {
    // so valida depois de conectar no broker; se reiniciar antes disso o bootloader faz rollback
    if (!valid_firmware) {
        OtaManager::set_valid_version();
        valid_firmware = true;
    }

    std::string topicCmd = "commands/" + g_deviceId + "/#";
    MqttManager::subscribe(topicCmd, 1);

    char topic[128];
    snprintf(topic, sizeof(topic), "status/%s", g_deviceId.c_str());
    std::string ssid = NetManager::getSSID();

    // ports that activate without a separate provisioning firmware announce it here, once
    if (gov::kv::get_int("crypto_store", "prov_announce", 0) == 1) {
        publish_proto_status(topic, g_macAddress.get().c_str(), firmware_version.get().c_str(),
                             ssid.c_str(), (uint32_t)DeviceState::PROVISIONING_SUCCESS);
        gov::kv::set_int("crypto_store", "prov_announce", 0);
    }

    if (gov::kv::get_int("ota_store", "ota_notified", 1) == 0) {
        // OTA e rollback comandado zeram ota_notified via mesmo mecanismo do
        // bootloader — distingue pelo lastCommand pra publicar o estado certo.
        bool cmdPending  = gov::kv::get_int("command_store", "commandNotified", 1) == 0;
        bool wasRollback = cmdPending && gov::kv::get_str("command_store", "lastCommand") == "FIRMWARE_ROLLBACK";

        if (wasRollback) {
            char detail[64];
            snprintf(detail, sizeof(detail), "{\"command\":\"FIRMWARE_ROLLBACK\"}");
            AppState::transition(DeviceState::COMMAND_COMPLETE, {TAG, "handle_boot_audit"});
            SLOG_I("Rollback comandado concluído — publicando COMMAND_COMPLETE.");
            publish_proto_status(topic, g_macAddress.get().c_str(), firmware_version.get().c_str(),
                                 ssid.c_str(), (uint32_t)AppState::get(), detail);
            gov::kv::set_int("command_store", "commandNotified", 1);
        } else {
            AppState::transition(DeviceState::OTA_SUCCESSFUL, {TAG, "handle_boot_audit"});
            SLOG_I("OTA_SUCCESSFUL detectado, publicando status.");
            publish_proto_status(topic, g_macAddress.get().c_str(), firmware_version.get().c_str(),
                                 ssid.c_str(), (uint32_t)AppState::get());
        }
        gov::kv::set_int("ota_store", "ota_notified", 1);
        clear_ota_running();
        // Vai pra SENSORS_INIT (não OPERATIONAL direto), precisa descobrir sensores
        AppState::transition(DeviceState::SENSORS_INIT, {TAG, "handle_boot_audit"});
        return;
    }

    // Crash counting needs the port to tell why the device restarted
    g_reset_reason = gov::reset_reason();
    bool crashed = g_reset_reason == GOV_RESET_WDT ||
                   g_reset_reason == GOV_RESET_TASK_WDT ||
                   g_reset_reason == GOV_RESET_INT_WDT ||
                   g_reset_reason == GOV_RESET_PANIC;
    if (crashed && boot_part_changed) {
        SLOG_W("Crash veio da outra particao (rollback do bootloader), nao conta pra esta imagem.");
        crashed = false;
    }
    if (crashed) {
        crashCount = gov::kv::get_int(NVS_NAMESPACE, "crash_count", 0) + 1;
        gov::kv::set_int(NVS_NAMESPACE, "crash_count", crashCount);
        SLOG_W("Crash count: [%d]", crashCount);
    } else {
        gov::kv::set_int(NVS_NAMESPACE, "crash_count", 0);
    }

    if (crashCount >= CFG.max_crash_count) {
        SLOG_E("LIMITE DE CRASH ATINGIDO — invalidando firmware");
        gov::kv::set_int(NVS_NAMESPACE, "crash_count", 0);
        // crash type of the last reset goes with the reason (fits the 24-char buffer of older images)
        std::string reason = std::string("crashCount:") + gov::reset_reason_str(g_reset_reason);
        OtaManager::set_invalid_version(reason);
    }

    std::string invalidVer;
    std::string rollback_msg;
    std::string lastTarget = gov::kv::get_str("ota_store", "target_ver");

    if (!lastTarget.empty() && OtaManager::verify_rollback(rollback_msg, invalidVer)) {
        SLOG_W("Rollback detectado. Versao invalida: %s", invalidVer.c_str());

        firmware_version.set(gov::kv::get_str(NVS_NAMESPACE, "fw_version"));
        std::string reason = gov::kv::get_str("ota_store", "rollbackReason");
        // empty = this image did not invalidate it: the bootloader reverted an image that never validated
        if (reason.empty()) {
            reason = std::string("bootloader_rollback:") + gov::reset_reason_str(gov::reset_reason());
        }

        std::string invalidSha = gov::kv::get_str("ota_store", "invalid_sha");

        char detail[256];
        snprintf(detail, sizeof(detail), "{\"invalid_ver\":\"%s\",\"invalid_sha\":\"%s\",\"reason\":\"%s\"}",
                 invalidVer.c_str(), invalidSha.c_str(), reason.c_str());

        AppState::transition(DeviceState::FIRMWARE_ROLLBACK, {TAG, "verify_rollback"});
        publish_proto_status(topic, g_macAddress.get().c_str(), firmware_version.get().c_str(),
                             ssid.c_str(), (uint32_t)AppState::get(), detail);
        clear_ota_running();

        // reported once; a stale reason would be sent again on the next rollback
        gov::kv::erase("ota_store", "rollbackReason");
    } else if (!lastTarget.empty()) {
        SLOG_W("OTA v%s abortado (download incompleto)", lastTarget.c_str());

        firmware_version.set(gov::kv::get_str(NVS_NAMESPACE, "fw_version"));

        AppState::setError(ErrorCode::OTA_FAIL, "Error while updating to new firmware.",
            {TAG, "verify_and_update"},
            {{"attempted_version", lastTarget}, {"current_version", firmware_version.get()}});

        gov::kv::erase("ota_store", "target_ver");
        clear_ota_running();
    }

    // OTA interrupted by a reset before reporting its result
    std::string runningVer = gov::kv::get_str("ota_store", "running_ver");
    if (!runningVer.empty()) {
        const char* why = gov::reset_reason_str(gov::reset_reason());
        SLOG_W("OTA v%s interrompido por reset (%s) sem resultado reportado", runningVer.c_str(), why);
        AppState::setError(ErrorCode::OTA_FAIL,
            std::string("OTA interrupted by reset (") + why + ")",
            {TAG, "handle_boot_audit"},
            {{"attempted_version", runningVer},
             {"current_version", firmware_version.get()},
             {"reset_reason", why}});
        clear_ota_running();
    }

    // WIFI_SWITCH reached the broker on the new network: it becomes the primary
    if (wifi_switch_stage() == SWITCH_TRYING) {
        s_switch_started_us = 0;
        swap_networks();
        SLOG_I("Troca de rede concluída: [%s] é a principal", gov::kv::get_str("crypto_store", "wifi_ssid").c_str());
    }

    // PLATFORM_SET: token and broker of the new address answered, there is no way back from here
    if (s_platform_trial) {
        gov::kv::set_int("crypto_store", "plat_switch", GOV_PLATFORM_COMMITTING);
        commit_platform();
        s_platform_trial = false;
        AppState::resolveError(ErrorCode::PLATFORM_SET_FAILED);
        SLOG_I("Plataforma nova confirmada: %s", CFG.mqtt_broker_uri);
    }
    sync_identity();

    if (gov::kv::get_int("command_store", "commandNotified", 1) == 0) publish_command_complete();

    AppState::resolveError(ErrorCode::MQTT_INIT_FAIL);
    AppState::resolveError(ErrorCode::MQTT_DISCONNECTED);

    // Sempre passa por SENSORS_INIT: resolves enfileirados sao drenados pelo main loop depois
    AppState::transition(DeviceState::SENSORS_INIT, {TAG, "handle_boot_audit"});
}

// Running an update that has not reached the broker yet: only a restart lets the bootloader roll it back
static bool update_unconfirmed() {
    const gov_ota_port_t* ota = gov::port().ota;
    return !valid_firmware && ota != nullptr && ota->pending_verify != nullptr && ota->pending_verify();
}

// Restarts (or sleeps, in a deep sleep cycle) a device whose operational tasks never started
// (or an unconfirmed update); from then on the task watchdog and, in the cycle, end_cycle_if_done take over.
static void boot_timeout_task(void* /*pv*/) {
    for (uint32_t waited_s = 1; waited_s <= CFG.boot_timeout_s; waited_s++) {
        gov::sleep_ms(1000);
        // the deep sleep cycle bounds its OPERATIONAL time itself (end_cycle_if_done)
        if (s_tasks_started && !update_unconfirmed()) {
            GLOGI(TAG, "OPERATIONAL em %us: boot timeout cancelado.", (unsigned)waited_s);
            return;
        }
    }

    GLOGE(TAG, "Boot timeout: device ligado a mais de %u segundos (estado atual: %s)",
        (unsigned)CFG.boot_timeout_s, AppState::toString(AppState::get()));

    if (sleep_cycle()) {
        enter_deep_sleep(CFG.deep_sleep_wake_interval_s, HIBERNATION_REASON_TIMEOUT);
    }
    gov::port().restart();
}

#define TELEMETRY_ACK_TIMEOUT_MS 5000
#define TASK_STACK_TELEMETRY     6144   // runs the app hooks (read_telemetry, battery) and the sensor plugins' collect
#define TASK_STACK_PUBLISH       6144   // publishes from its own stack, TLS included over mqtts/wss

// Appends a varint field to an encoded message (a later field wins over an earlier one)
static size_t put_varint_field(uint8_t* p, uint32_t field, uint64_t v) {
    size_t n = 0;
    uint64_t key = (uint64_t)field << 3;
    do { p[n++] = (uint8_t)((key & 0x7f) | (key > 0x7f ? 0x80 : 0)); key >>= 7; } while (key);
    do { p[n++] = (uint8_t)((v & 0x7f) | (v > 0x7f ? 0x80 : 0)); v >>= 7; } while (v);
    return n;
}

// A reading taken before the clock was set: its time comes from the uptime once the clock is known,
// otherwise its age goes along so the server can place it
static size_t add_reading_time(uint8_t* payload, size_t len, int64_t taken_us) {
    int64_t age_ms = (gov::now_us() - taken_us) / 1000;
    if (age_ms < 0) age_ms = 0;
    int64_t now = clock_ms();
    if (now) {
        int64_t at = now - age_ms;
        len += put_varint_field(payload + len, DeviceTelemetry_timestamp_tag, (uint64_t)(at / 1000));
        len += put_varint_field(payload + len, DeviceTelemetry_timestamp_ms_tag, (uint64_t)at);
    } else if (age_ms > 0) {
        len += put_varint_field(payload + len, DeviceTelemetry_age_ms_tag, (uint64_t)age_ms);
    }
    return len;
}

// Sends the buffered telemetry oldest first; a reading leaves the buffer only after the PUBACK
static void telemetry_sender_task(void* /*pvParameters*/) {
    static uint8_t payload[TelemetryBuffer::SLOT_BYTES + 32];   // room for the appended time fields
    char topic[128];
    snprintf(topic, sizeof(topic), "telemetry/%s", g_deviceId.c_str());
    bool draining = false;

    WatchdogManager::addToCurrentTask();
    while (true) {
        WatchdogManager::reset();
        size_t pending = TelemetryBuffer::count();
        if (pending == 0 || !MqttManager::isConnected()) {
            if (pending == 0 && draining) {
                SLOG_I("Leituras guardadas enviadas");
                draining = false;
            }
            gov::sleep_ms(1000);
            continue;
        }
        if (pending > 1 && !draining) {
            SLOG_I("Conexao de volta: enviando %u leituras guardadas", (unsigned)pending);
            draining = true;
        }

        size_t len = 0;
        uint32_t seq = 0;
        int64_t taken_us = 0;
        bool has_time = true;
        if (!TelemetryBuffer::peek(payload, &len, &seq, &taken_us, &has_time)) continue;
        if (!has_time) len = add_reading_time(payload, len, taken_us);
        if (MqttManager::publishConfirmed(payload, len, topic, TELEMETRY_ACK_TIMEOUT_MS)) {
            TelemetryBuffer::pop(seq);
        } else {
            gov::sleep_ms(2000);
        }
    }
}

// Once per boot; offline the device never stays in OPERATIONAL long enough for handle_operational to do it
static void start_operational_tasks() {
    if (!s_tasks_started) {
        if (CFG.telemetry_buffer && TelemetryBuffer::init(CFG.telemetry_buffer_size)) {
            gov::start_thread("tele_send", TASK_STACK_PUBLISH, 5, telemetry_sender_task, nullptr);
        }
        gov::start_thread("telemetry", TASK_STACK_TELEMETRY, 4, telemetry_task,      nullptr);
        gov::start_thread("status",    4096,                 4, status_task,         nullptr);
        gov::start_thread("mqtt_pub",  TASK_STACK_PUBLISH,   5, mqtt_publisher_task, nullptr);
        s_tasks_started = true;
        SLOG_I("Tasks operacionais iniciadas (telemetria %us / status %us) | Sensores: %s",
               (unsigned)(CFG.telemetry_interval_ms / 1000), (unsigned)(CFG.status_interval_ms / 1000),
               g_activeSensors.empty() ? "(nenhum)" : g_activeSensors.c_str());
    }
}

static void handle_operational() {
    start_operational_tasks();
    if (CommandProcessor::takeCompletedNow()) {
        sync_identity();
        publish_command_complete();
        AppState::transition(DeviceState::OPERATIONAL, {TAG, "handle_operational"});
    }
    gov::sleep_ms(500);
}

// Quotes, backslashes and control chars escaped for a JSON string (SSIDs can hold any of them)
static std::string json_escape(const std::string& in) {
    std::string out;
    for (unsigned char c : in) {
        if (c == '"' || c == '\\') { out += '\\'; out += (char)c; }
        else if (c < 0x20) { char b[8]; snprintf(b, sizeof(b), "\\u%04x", c); out += b; }
        else out += (char)c;
    }
    return out;
}

// No network or platform: a sleep cycle sleeps until the next wake, otherwise the device runs without them
// In a sleep cycle the publisher sleeps once this wake's reading is kept
static void go_offline(const char* why) {
    if (!s_offline) {
        s_offline = true;
        if (sleep_cycle()) SLOG_W("%s: lendo os sensores e dormindo ate o proximo ciclo", why);
        else               SLOG_W("%s: seguindo sem conexao, com nova tentativa periodica", why);
    }
    if (!s_tasks_started) {
        AppState::transition(DeviceState::SENSORS_INIT, {TAG, "go_offline"});
        return;
    }
    gov::sleep_ms(500);
}

// Waits for the first broker connection; gives up as soon as the platform is known to be away
static void handle_mqtt_waiting() {
    for (int i = 0; i < 25 && !MqttManager::bootAuditPending(); i++) gov::sleep_ms(200);
    if (!MqttManager::bootAuditPending() && MqttManager::unreachable() && (sleep_cycle() || !s_tasks_started)) {
        go_offline("Plataforma fora");
    }
}

static void handle_error() {
    SLOG_E("Handler de erro. Eventos na fila: %s", AppState::hasQueuedErrors() ? "SIM" : "NÃO");

    if (!AppState::hasQueuedErrors()) {
        telemetryPublished = false;
        statusPublished    = false;
        AppState::transition(DeviceState::OPERATIONAL, {TAG, "handle_error"});
        return;
    }

    if (!NetManager::isConnected()) {
        if (s_net_failed && (sleep_cycle() || !s_tasks_started)) {
            go_offline("Sem Wi-Fi");
            return;
        }
        SLOG_W("Sem conectividade. Aguardando 10s antes de reconectar WiFi...");
        gov::sleep_ms(10000);
        // pode ter reconectado sozinho durante a espera
        if (!NetManager::isConnected()) {
            AppState::transition(DeviceState::WIFI_CONNECTING, {TAG, "handle_error"});
        }
        return;
    }

    if (!MqttManager::isConnected()) {
        if (MqttManager::unreachable() && (sleep_cycle() || !s_tasks_started)) {
            go_offline("Plataforma fora");
            return;
        }
        SLOG_W("MQTT desconectado. Aguardando reconexão...");
        MqttManager::tryReconnect();
        for (int i = 0; i < 30 && !MqttManager::isConnected(); i++) gov::sleep_ms(500);
        return;
    }

    char topicErr[128];
    snprintf(topicErr, sizeof(topicErr), "error/%s", g_deviceId.c_str());
    std::string ssid = NetManager::getSSID();

    while (AppState::hasQueuedErrors()) {
        AppError e = AppState::popError();

        std::string src_str = e.source.className + "::" + e.source.method;
        std::string details_str;
        if (!e.details.empty()) {
            details_str = "{";
            for (auto it = e.details.begin(); it != e.details.end(); ++it) {
                details_str += "\"" + json_escape(it->first) + "\": \"" + json_escape(it->second) + "\"";
                if (std::next(it) != e.details.end()) details_str += ", ";
            }
            details_str += "}";
        }

        if (e.resolved) {
            SLOG_I("Publicando resolução de [%s]", AppState::toString(e.code));
        } else {
            SLOG_E("Publicando erro [%s]: %s", AppState::toString(e.code), e.msg.c_str());
        }

        publish_proto_error(topicErr,
                            g_deviceId.c_str(),
                            g_macAddress.get().c_str(),
                            firmware_version.get().c_str(),
                            ssid.c_str(),
                            (uint32_t)e.code,
                            e.msg.c_str(),
                            src_str.c_str(),
                            e.resolved,
                            e.details.empty() ? nullptr : details_str.c_str());

        if (e.code == ErrorCode::OTA_FAIL && !e.resolved) clear_ota_running();
    }

    if (AppState::hasActiveErrors()) {
        SLOG_W("Erros ativos sem resolução. Retomando operação.");
    } else {
        SLOG_I("Todos os erros resolvidos.");
    }

    // Reseta flags de ciclo antes de voltar pra OPERATIONAL
    telemetryPublished = false;
    statusPublished    = false;

    AppState::transition(DeviceState::OPERATIONAL, {TAG, "handle_error"});
}

static void handle_waiting_instruction() {
    SLOG_W("Waiting instruction...");

    gov::sleep_ms(5000);
    // while (1) {
    //     WatchdogManager::reset();
    //     gov::sleep_ms(5000);
    // }
}

// =============================================================================
//  API 
// =============================================================================

void gov_config_defaults(gov_config_t* cfg) {
    if (cfg == nullptr) return;
    *cfg = {};
    cfg->mqtt_broker_uri            = "mqtt://REPLACE_ME:1883";
    cfg->keycloak_url               = "http://REPLACE_ME:8080";
    cfg->keycloak_realm             = "IOT-REALM";
    cfg->token_margin_s             = 300;
    cfg->jwt_retry_s                = 60;
    cfg->telemetry_interval_ms      = 5000;
    cfg->status_interval_ms         = 30000;
    cfg->telemetry_buffer           = false;
    cfg->telemetry_buffer_size      = 360;
    cfg->max_net_retries            = 10;
    cfg->max_crash_count            = 3;
    cfg->boot_timeout_s             = 120;
    cfg->time_refresh_every_n_boots = 24;
    cfg->external_time_timeout_ms   = 45000;
    cfg->ntp_server                 = "pool.ntp.org";
    cfg->deep_sleep_cycle           = false;
    cfg->deep_sleep_wake_interval_s = 300;
    cfg->deep_sleep_stall_s         = 60;
    cfg->battery_hibernation        = false;
    cfg->battery_critical_mv        = 3200;
    cfg->battery_hysteresis_mv      = 400;
    cfg->battery_critical_streak    = 5;
    cfg->battery_wake_interval_s    = 3600;
    cfg->wifi_switch_broker_timeout_s = 60;
    cfg->platform_switch_timeout_s  = 120;
}

// Entries the core cannot work without
static bool port_is_complete(const gov_port_t* p) {
    return p->log && p->now_us && p->sleep_ms && p->restart && p->thread_start &&
           p->mutex_create && p->mutex_lock && p->mutex_unlock &&
           p->sem_create && p->sem_take && p->sem_give &&
           p->kv_init && p->kv_get_str && p->kv_set_str && p->kv_get_int && p->kv_set_int && p->kv_erase &&
           p->net_connect && p->net_is_connected && p->net_info &&
           p->mqtt_start && p->mqtt_reconnect && p->mqtt_disconnect &&
           p->mqtt_publish && p->mqtt_subscribe && p->mqtt_stop;
}

static void log_capabilities() {
    const gov_port_t& p = gov::port();
    GLOGI(TAG, "Hardware: HTTP:%s | OTA:%s | deep sleep:%s | watchdog:%s | relogio:%s | NTP:%s | motivo de reset:%s",
          p.http_request ? "sim" : "nao", p.ota ? "sim" : "nao", p.deep_sleep ? "sim" : "nao",
          p.wdt_init ? "sim" : "nao", p.set_time ? "sim" : "nao", p.ntp_sync ? "sim" : "nao",
          p.reset_reason ? "sim" : "nao");
    if (CFG.deep_sleep_cycle && !can_sleep())    GLOGW(TAG, "Ciclo de deep sleep configurado, mas o hardware nao dorme: ignorado.");
    if (CFG.battery_hibernation && !battery_guard()) GLOGW(TAG, "Hibernacao por bateria configurada, mas falta deep sleep ou leitura de bateria: ignorada.");
    if (!p.http_request) GLOGE(TAG, "Sem HTTP nao ha como obter o token: o device nao vai conectar no broker.");
}

gov_err_t governance_core_run(const gov_port_t* port, const gov_config_t* cfg, const governance_hooks_t* hooks) {
    if (port == nullptr || hooks == nullptr || !port_is_complete(port)) {
        return GOV_ERR_INVALID_ARG;
    }

    if (cfg != nullptr) s_config = *cfg;
    else                gov_config_defaults(&s_config);
    s_hooks = *hooks;
    gov::bind(port, &s_config);
    log_capabilities();

    // Boot timeout — cria ANTES de qualquer inicialização pesada.
    gov::start_thread("boot_wd", 4096, 1, boot_timeout_task, nullptr);

    if (s_hooks.display_lcd) s_hooks.display_lcd(240, 320);

    if (battery_guard()) {
        gov::port().kv_init();
        check_wake_from_low_battery();
    }

    AppState::init();
    if (s_hooks.on_state_change) {
        AppState::setListener(s_hooks.on_state_change);
        s_hooks.on_state_change(AppState::toString(AppState::get()), nullptr, false);
    }

    WatchdogManager::init(60000, true);
    WatchdogManager::addToCurrentTask();

    while (true) {
        WatchdogManager::reset();

        // Se estamos em OPERATIONAL mas erros foram enfileirados (ex: resolves
        // do handle_boot_audit, ou erros gerados por tasks async), redireciona
        // pra ERROR pra drenar a fila. Sem isso, resolves ficam presos ate um
        // proximo setError disparar transicao pra ERROR.
        if (AppState::get() == DeviceState::OPERATIONAL && AppState::hasQueuedErrors()) {
            AppState::transition(DeviceState::ERROR, {TAG, "main_loop"});
        }
        check_switch_timeout();
        check_platform_timeout();
        check_link_lost();
        if (MqttManager::takeBootAudit()) {
            AppState::transition(DeviceState::BOOT_AUDIT, {TAG, "main_loop"});
        }

        switch (AppState::get()) {
            case DeviceState::NVS_INIT:              handle_nvs_init();               break;
            case DeviceState::WIFI_CONNECTING:       handle_wifi_connecting();        break;
            case DeviceState::TIME_SYNC:             handle_time_sync();              break;
            case DeviceState::MQTT_INIT:             handle_mqtt_connecting();        break;
            case DeviceState::MQTT_WAITING_CONNECT:  handle_mqtt_waiting();           break;
            case DeviceState::ERROR:                 handle_error();                  break;
            case DeviceState::BOOT_AUDIT:            handle_boot_audit();             break;
            case DeviceState::SENSORS_INIT:          handle_sensor_discovery();       break;
            case DeviceState::WAITING_RESPONSE:      handle_waiting_instruction();    break;
            case DeviceState::OPERATIONAL:           handle_operational();            break;
            case DeviceState::OTA_FOUND:
            case DeviceState::OTA_DOWNLOADING:
            case DeviceState::FIRMWARE_ROLLBACK:
            case DeviceState::OTA_SUCCESSFUL:
            case DeviceState::HTTP_INIT:
            case DeviceState::HTTP_REQUEST:
            case DeviceState::REBOOTING:
            case DeviceState::PROVISIONING_SUCCESS:
            case DeviceState::PROVISIONING:
            case DeviceState::WIFI_AP_MODE:
            case DeviceState::COMMAND_COMPLETE:
            case DeviceState::CRITICAL_BATTERY:      gov::sleep_ms(100);  break;
        }
    }

    return GOV_OK;  // inatingível
}
