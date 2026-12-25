#include "gov_port_posix.h"

#include <sys/time.h>
#include <stdlib.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <mutex>

namespace posix_port {

static Sim                  s_sim;
static std::recursive_mutex s_lock;      // guards s_sim
static std::atomic<gov_mqtt_event_cb_t> s_mqtt_cb{nullptr};
static std::atomic<bool>    s_mqtt_connected{false};
static int                  s_msg_id = 0;

Sim& sim() { return s_sim; }
SimLock::SimLock()  { s_lock.lock(); }
SimLock::~SimLock() { s_lock.unlock(); }

void reset_sim() {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    s_sim = Sim();
}

static int64_t mono_us() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000LL + ts.tv_nsec / 1000;
}

bool wait_for(const std::function<bool()>& cond, int timeout_ms) {
    int64_t deadline = mono_us() + (int64_t)timeout_ms * 1000;
    while (mono_us() < deadline) {
        {
            std::lock_guard<std::recursive_mutex> g(s_lock);
            if (cond()) return true;
        }
        usleep(5000);
    }
    return false;
}

void kv_set(const std::string& ns, const std::string& key, const std::string& value) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    s_sim.kv[ns + "/" + key] = value;
}

std::string kv_get(const std::string& ns, const std::string& key) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    auto it = s_sim.kv.find(ns + "/" + key);
    return it == s_sim.kv.end() ? "" : it->second;
}

// ── required ────────────────────────────────────────────────────────────────

static void p_log(gov_log_level_t level, const char* tag, const char* fmt, va_list args) {
    char line[512];
    int n = snprintf(line, sizeof(line), "%c [%s] ", "EWID"[level], tag);
    vsnprintf(line + n, sizeof(line) - n, fmt, args);
    std::lock_guard<std::recursive_mutex> g(s_lock);
    s_sim.log.push_back(line);
    if (getenv("GOV_LOG")) fprintf(stderr, "%s\n", line);
}

static void p_sleep(uint32_t ms) { usleep((useconds_t)ms * 1000); }

static void p_restart() {
    { std::lock_guard<std::recursive_mutex> g(s_lock); s_sim.restarts++; }
    // a real board never comes back from this call
    for (;;) usleep(100000);
}

struct ThreadArgs { void (*fn)(void*); void* arg; std::string name; };

// Name of the core thread running here; the watchdog records feeds under it
static thread_local std::string t_name = "core";

static void* thread_main(void* p) {
    ThreadArgs a = *(ThreadArgs*)p;
    delete (ThreadArgs*)p;
    t_name = a.name;
    a.fn(a.arg);
    return nullptr;
}

static bool p_thread(const char* name, uint32_t, int, void (*fn)(void*), void* arg) {
    pthread_t t;
    if (pthread_create(&t, nullptr, thread_main, new ThreadArgs{fn, arg, name ? name : ""}) != 0) return false;
    pthread_detach(t);
    return true;
}

static void note_sync_created() { std::lock_guard<std::recursive_mutex> g(s_lock); s_sim.sync_created_by.push_back(t_name); }

static gov_mutex_t p_mutex_create() {
    note_sync_created();
    auto* m = new pthread_mutex_t;
    pthread_mutex_init(m, nullptr);
    return m;
}
static void        p_mutex_lock(gov_mutex_t m)   { pthread_mutex_lock((pthread_mutex_t*)m); }
static void        p_mutex_unlock(gov_mutex_t m) { pthread_mutex_unlock((pthread_mutex_t*)m); }

struct BinSem { pthread_mutex_t m; pthread_cond_t c; bool set; };

static gov_sem_t p_sem_create() {
    note_sync_created();
    auto* s = new BinSem;
    pthread_mutex_init(&s->m, nullptr);
    pthread_condattr_t attr;
    pthread_condattr_init(&attr);
    pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
    pthread_cond_init(&s->c, &attr);
    s->set = false;
    return s;
}

static bool p_sem_take(gov_sem_t h, uint32_t timeout_ms) {
    auto* s = (BinSem*)h;
    struct timespec until;
    clock_gettime(CLOCK_MONOTONIC, &until);
    until.tv_sec  += timeout_ms / 1000;
    until.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
    if (until.tv_nsec >= 1000000000L) { until.tv_sec++; until.tv_nsec -= 1000000000L; }

    pthread_mutex_lock(&s->m);
    while (!s->set) {
        if (pthread_cond_timedwait(&s->c, &s->m, &until) != 0) break;
    }
    bool got = s->set;
    s->set = false;
    pthread_mutex_unlock(&s->m);
    return got;
}

static void p_sem_give(gov_sem_t h) {
    auto* s = (BinSem*)h;
    pthread_mutex_lock(&s->m);
    s->set = true;
    pthread_cond_signal(&s->c);
    pthread_mutex_unlock(&s->m);
}

static bool p_kv_init() { std::lock_guard<std::recursive_mutex> g(s_lock); return !s_sim.kv_broken; }

static bool id_reset_main() {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    s_sim.kv.clear();
    s_sim.kv_broken = false;
    s_sim.kv_resets++;
    return true;
}
static bool id_open_copy(bool) { return true; }
static bool id_copy_get(const char* key, char* out, size_t len) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    auto it = s_sim.identity.find(key);
    if (it == s_sim.identity.end()) return false;
    snprintf(out, len, "%s", it->second.c_str());
    return true;
}
static bool id_copy_set(const char* key, const char* value) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    s_sim.identity[key] = value;
    return true;
}

static bool host_down(const char* url) {
    for (const auto& h : s_sim.hosts_down) if (strstr(url, h.c_str())) return true;
    return false;
}

static bool p_kv_get_str(const char* ns, const char* key, char* out, size_t len) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    auto it = s_sim.kv.find(std::string(ns) + "/" + key);
    if (it == s_sim.kv.end()) return false;
    snprintf(out, len, "%s", it->second.c_str());
    return true;
}

static bool p_kv_set_str(const char* ns, const char* key, const char* value) {
    kv_set(ns, key, value);
    return true;
}

static bool p_kv_get_int(const char* ns, const char* key, int32_t* out) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    auto it = s_sim.kv.find(std::string(ns) + "/" + key);
    if (it == s_sim.kv.end()) return false;
    *out = (int32_t)strtol(it->second.c_str(), nullptr, 10);
    return true;
}

static bool p_kv_set_int(const char* ns, const char* key, int32_t value) {
    kv_set(ns, key, std::to_string(value));
    return true;
}

static bool p_kv_erase(const char* ns, const char* key) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    s_sim.kv.erase(std::string(ns) + "/" + key);
    return true;
}

static bool p_net_connect(const gov_net_config_t* cfg, void (*progress)(void)) {
    if (progress) progress();
    std::lock_guard<std::recursive_mutex> g(s_lock);
    std::string ssid = cfg && cfg->ssid ? cfg->ssid : "";
    s_sim.net_ssids_tried.push_back(ssid);
    if (!s_sim.net_up || s_sim.ssids_down.count(ssid)) { s_sim.connected_ssid.clear(); return false; }
    s_sim.connected_ssid = ssid;
    s_sim.net_gave_up = false;
    return true;
}

static bool p_net_is_connected() {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    return s_sim.net_up && !s_sim.connected_ssid.empty();
}

static bool p_net_gave_up() {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    return s_sim.net_gave_up;
}

static void p_net_info(gov_net_info_t* out) {
    snprintf(out->ip,   sizeof(out->ip),   "10.0.0.2");
    snprintf(out->mac,  sizeof(out->mac),  "AA:BB:CC:DD:EE:FF");
    std::string ssid;
    { std::lock_guard<std::recursive_mutex> g(s_lock); ssid = s_sim.connected_ssid; }
    snprintf(out->ssid, sizeof(out->ssid), "%s", ssid.c_str());
    out->rssi = -55;
}

static void mqtt_emit(gov_mqtt_event_id_t id, int msg_id = 0) {
    gov_mqtt_event_t ev = {};
    ev.id = id;
    ev.msg_id = msg_id;
    ev.connect_rc = -1;
    if (gov_mqtt_event_cb_t cb = s_mqtt_cb) cb(&ev);
}

// Events come from another thread, like a real client
static void* connect_thread(void*) {
    usleep(20000);
    bool up;
    {
        std::lock_guard<std::recursive_mutex> g(s_lock);
        up = s_sim.broker_up && p_net_is_connected() && !(s_sim.mqtt_uris.size() && host_down(s_sim.mqtt_uris.back().c_str()));
    }
    s_mqtt_connected = up;
    mqtt_emit(up ? GOV_MQTT_CONNECTED : GOV_MQTT_DISCONNECTED);
    return nullptr;
}

static void connect_async(const char* uri) {
    { std::lock_guard<std::recursive_mutex> g(s_lock); s_sim.mqtt_uris.push_back(uri ? uri : ""); }
    pthread_t t;
    pthread_create(&t, nullptr, connect_thread, nullptr);
    pthread_detach(t);
}

static bool p_mqtt_start(const gov_mqtt_config_t* cfg, gov_mqtt_event_cb_t cb) {
    if (cfg->username == nullptr || cfg->username[0] == '\0') return false;
    s_mqtt_cb = cb;
    connect_async(cfg->uri);
    return true;
}

static bool p_mqtt_reconnect(const gov_mqtt_config_t* cfg) { connect_async(cfg->uri); return true; }

static void* disconnect_thread(void*) {
    usleep(5000);
    s_mqtt_connected = false;
    mqtt_emit(GOV_MQTT_DISCONNECTED);
    return nullptr;
}

static void p_mqtt_disconnect() {
    pthread_t t;
    pthread_create(&t, nullptr, disconnect_thread, nullptr);
    pthread_detach(t);
}

static void* ack_thread(void* p) {
    usleep(2000);
    mqtt_emit(GOV_MQTT_PUBLISHED, (int)(intptr_t)p);
    return nullptr;
}

static int p_mqtt_publish(const char* topic, const uint8_t* data, size_t len, int qos) {
    if (!s_mqtt_connected) return -1;
    int id;
    {
        std::lock_guard<std::recursive_mutex> g(s_lock);
        s_sim.published.push_back({topic, std::string((const char*)data, len), qos});
        id = ++s_msg_id;
    }
    if (qos > 0) {
        pthread_t t;
        pthread_create(&t, nullptr, ack_thread, (void*)(intptr_t)id);
        pthread_detach(t);
    }
    return id;
}

static int p_mqtt_subscribe(const char* topic, int) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    s_sim.subscriptions.push_back(topic);
    return ++s_msg_id;
}

static void p_mqtt_stop() { s_mqtt_connected = false; }

void broker_drop() {
    { std::lock_guard<std::recursive_mutex> g(s_lock); s_sim.broker_up = false; }
    s_mqtt_connected = false;
    mqtt_emit(GOV_MQTT_DISCONNECTED);
}

void net_drop() {
    {
        std::lock_guard<std::recursive_mutex> g(s_lock);
        s_sim.ssids_down.insert(s_sim.connected_ssid);
        s_sim.connected_ssid.clear();
        s_sim.net_gave_up = true;
    }
    s_mqtt_connected = false;
    mqtt_emit(GOV_MQTT_DISCONNECTED);
}

void broker_send(const std::string& topic, const std::string& payload) {
    gov_mqtt_event_t ev = {};
    ev.id = GOV_MQTT_DATA;
    ev.topic = topic.data();     ev.topic_len = topic.size();
    ev.data  = payload.data();   ev.data_len  = payload.size();
    if (gov_mqtt_event_cb_t cb = s_mqtt_cb) cb(&ev);
}

// ── optional ────────────────────────────────────────────────────────────────

static bool p_http(const gov_http_request_t* req, gov_http_body_cb_t on_body, void* ctx,
                   int* status_out, char* err, size_t err_len) {
    int ttl;
    {
        std::lock_guard<std::recursive_mutex> g(s_lock);
        s_sim.http_requests++;
        if (!s_sim.net_up) { snprintf(err, err_len, "no network"); return false; }
        ttl = s_sim.token_ttl_s;
    }
    if (strstr(req->url, "/protocol/openid-connect/token") == nullptr) { *status_out = 404; return true; }
    {
        std::lock_guard<std::recursive_mutex> g(s_lock);
        s_sim.token_requests++;
        s_sim.token_urls.push_back(req->url);
        if (!s_sim.kc_up || host_down(req->url)) { *status_out = 503; return true; }
        if (!s_sim.secret_ok) { *status_out = 401; return true; }
    }
    char body[160];
    int n = snprintf(body, sizeof(body), "{\"access_token\":\"jwt-%d\",\"expires_in\":%d}", (int)s_sim.http_requests, ttl);
    on_body(body, (size_t)n, ctx);
    *status_out = 200;
    return true;
}

static bool ota_download(const char* url, const gov_ota_progress_t* progress, char* err, size_t err_len) {
    int ms;
    {
        std::lock_guard<std::recursive_mutex> g(s_lock);
        ms = s_sim.ota_download_ms;
        if (++s_sim.ota_running > s_sim.ota_max_parallel) s_sim.ota_max_parallel = s_sim.ota_running;
    }
    if (progress && progress->on_begin) progress->on_begin();
    for (int waited = 0; waited < ms; waited += 100) {
        usleep(100000);
        if (progress && progress->on_progress) progress->on_progress();
    }
    if (progress && progress->on_progress) progress->on_progress();
    { std::lock_guard<std::recursive_mutex> g(s_lock); s_sim.ota_running--; }
    if (strstr(url, "broken") != nullptr) { snprintf(err, err_len, "Error: Download incomplete"); return false; }
    std::lock_guard<std::recursive_mutex> g(s_lock);
    s_sim.ota_downloaded_url = url;
    return true;
}
static bool ota_pending_verify() { std::lock_guard<std::recursive_mutex> g(s_lock); return s_sim.ota_pending_verify; }
static bool ota_mark_valid()     { std::lock_guard<std::recursive_mutex> g(s_lock); s_sim.ota_marked_valid = true; s_sim.ota_pending_verify = false; return true; }
static bool ota_can_rollback()   { return true; }
static void ota_mark_invalid()   { p_restart(); }
static bool ota_last_invalid(char*, size_t) { return false; }
static bool ota_select_previous(char*, size_t) { return true; }
static bool ota_running_slot(char* label, size_t len) { snprintf(label, len, "ota_0"); return true; }

static const gov_ota_port_t s_ota = {
    ota_download, ota_pending_verify, ota_mark_valid, ota_can_rollback,
    ota_mark_invalid, ota_last_invalid, ota_select_previous, ota_running_slot,
};

static gov_reset_reason_t p_reset_reason() { std::lock_guard<std::recursive_mutex> g(s_lock); return s_sim.reset; }

static void p_deep_sleep(uint64_t seconds) {
    { std::lock_guard<std::recursive_mutex> g(s_lock); s_sim.deep_sleep_s = (long)seconds; }
    for (;;) usleep(100000);
}

static void p_wdt_init(uint32_t) {}
static void p_wdt_add()    { std::lock_guard<std::recursive_mutex> g(s_lock); s_sim.wdt_fed_us[t_name] = mono_us(); }
static void p_wdt_remove() { std::lock_guard<std::recursive_mutex> g(s_lock); s_sim.wdt_fed_us.erase(t_name); }
static void p_wdt_feed() {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    auto it = s_sim.wdt_fed_us.find(t_name);
    if (it != s_sim.wdt_fed_us.end()) it->second = mono_us();
}

int64_t now_us() { return mono_us(); }
static void* p_alloc_large(size_t bytes) { return calloc(1, bytes); }
static void p_set_time(int64_t) { s_sim.clock_valid = true; }
// A board never set reads 1970 + uptime
static int64_t p_wall_ms() {
    if (!s_sim.clock_valid) return mono_us() / 1000;
    struct timeval tv;
    gettimeofday(&tv, nullptr);
    return (int64_t)tv.tv_sec * 1000 + tv.tv_usec / 1000;
}
static bool p_ntp(const char*, uint32_t, void (*)(void)) {
    if (s_sim.ntp_ok) s_sim.clock_valid = true;
    return s_sim.ntp_ok;
}
static bool p_read_temp(float* out) { *out = s_sim.temp_c; return true; }

static std::vector<uint8_t>& tlm_region() {
    if (s_sim.tlm.size() != s_sim.tlm_size) s_sim.tlm.assign(s_sim.tlm_size, 0xFF);
    return s_sim.tlm;
}
static bool tlm_read(size_t off, void* out, size_t len) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    auto& r = tlm_region();
    if (off + len > r.size()) return false;
    memcpy(out, r.data() + off, len);
    return true;
}
// Like NOR flash: a write only clears bits; after a power cut nothing more is written
static bool tlm_write(size_t off, const void* data, size_t len) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    auto& r = tlm_region();
    if (off + len > r.size()) return false;
    const uint8_t* d = (const uint8_t*)data;
    for (size_t i = 0; i < len; i++) {
        if (s_sim.tlm_cut_after == 0) return false;
        if (s_sim.tlm_cut_after > 0) s_sim.tlm_cut_after--;
        r[off + i] &= d[i];
    }
    return true;
}
static bool tlm_erase(size_t off) {
    std::lock_guard<std::recursive_mutex> g(s_lock);
    auto& r = tlm_region();
    if (s_sim.tlm_cut_after == 0 || off % 4096 != 0 || off + 4096 > r.size()) return false;
    memset(r.data() + off, 0xFF, 4096);
    return true;
}

const gov_flash_store_t* tlm_store() {
    static gov_flash_store_t st;
    st.size = s_sim.tlm_size;
    st.sector_size = 4096;
    st.read = tlm_read;
    st.write = tlm_write;
    st.erase_sector = tlm_erase;
    return &st;
}

const gov_port_t* get() {
    static gov_port_t port;
    port = {};
    port.wall_ms = p_wall_ms;
    port.log = p_log;               port.now_us = mono_us;      port.sleep_ms = p_sleep;   port.restart = p_restart;
    port.thread_start = p_thread;
    port.mutex_create = p_mutex_create; port.mutex_lock = p_mutex_lock; port.mutex_unlock = p_mutex_unlock;
    port.sem_create = p_sem_create; port.sem_take = p_sem_take; port.sem_give = p_sem_give;
    port.kv_init = p_kv_init;       port.kv_get_str = p_kv_get_str; port.kv_set_str = p_kv_set_str;
    port.kv_get_int = p_kv_get_int; port.kv_set_int = p_kv_set_int; port.kv_erase = p_kv_erase;
    port.net_connect = p_net_connect; port.net_is_connected = p_net_is_connected; port.net_info = p_net_info;
    port.net_gave_up = p_net_gave_up;
    port.mqtt_start = p_mqtt_start; port.mqtt_reconnect = p_mqtt_reconnect; port.mqtt_disconnect = p_mqtt_disconnect;
    port.mqtt_publish = p_mqtt_publish; port.mqtt_subscribe = p_mqtt_subscribe; port.mqtt_stop = p_mqtt_stop;

    const Sim& s = s_sim;
    if (s.has_http)         port.http_request = p_http;
    if (s.has_ota)          port.ota = &s_ota;
    if (s.has_reset_reason) port.reset_reason = p_reset_reason;
    if (s.has_deep_sleep)   port.deep_sleep = p_deep_sleep;
    if (s.has_wdt)        { port.wdt_init = p_wdt_init; port.wdt_add = p_wdt_add; port.wdt_remove = p_wdt_remove; port.wdt_feed = p_wdt_feed; }
    if (s.has_clock)        port.set_time = p_set_time;
    if (s.has_ntp)          port.ntp_sync = p_ntp;
    if (s.has_temp)         port.read_temp_c = p_read_temp;
    if (s.has_psram)        port.alloc_large = p_alloc_large;
    if (s.has_tlm_store)    port.telemetry_store = tlm_store();
    static const gov_identity_io_t identity = { p_kv_init, id_reset_main, p_kv_get_str, p_kv_set_str, id_open_copy, id_copy_get, id_copy_set };
    if (s.has_identity)     port.identity = &identity;
    return &port;
}

}  // namespace posix_port
