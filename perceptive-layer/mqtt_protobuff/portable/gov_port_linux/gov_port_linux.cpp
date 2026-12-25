#include "gov_port_linux.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <limits.h>
#include <net/if.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <atomic>
#include <string>

#include <curl/curl.h>
#include <mosquitto.h>

// Starts without validation before the update is undone
#define MAX_PENDING_STARTS 3

static std::string s_home = "/var/lib/governance";
static void (*s_on_restart)(void) = nullptr;

// ── files ───────────────────────────────────────────────────────────────────

static std::string path(const std::string& rel) { return s_home + "/" + rel; }

static bool exists(const std::string& p) {
    struct stat st;
    return lstat(p.c_str(), &st) == 0;
}

static void make_dirs(const std::string& dir) {
    std::string cur;
    for (size_t i = 0; i <= dir.size(); i++) {
        if (i == dir.size() || dir[i] == '/') {
            if (!cur.empty()) mkdir(cur.c_str(), 0755);
        }
        if (i < dir.size()) cur += dir[i];
    }
}

static bool read_file(const std::string& p, std::string* out) {
    FILE* f = fopen(p.c_str(), "rb");
    if (!f) return false;
    out->clear();
    char buf[512];
    size_t n;
    while ((n = fread(buf, 1, sizeof(buf), f)) > 0) out->append(buf, n);
    fclose(f);
    return true;
}

// Readable only by the service user, whatever the umask: the values include the device secret
static FILE* create_private(const std::string& p) {
    int fd = open(p.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    return fd < 0 ? nullptr : fdopen(fd, "wb");
}

// Written to a temporary file and renamed: a power cut never leaves half a value
static bool write_file(const std::string& p, const std::string& data) {
    std::string tmp = p + ".tmp";
    FILE* f = create_private(tmp);
    if (!f) return false;
    bool ok = fwrite(data.data(), 1, data.size(), f) == data.size();
    ok = fflush(f) == 0 && ok;
    fsync(fileno(f));
    fclose(f);
    return ok && rename(tmp.c_str(), p.c_str()) == 0;
}

// Slot a link points to ("" when the link does not exist)
static std::string link_slot(const char* name) {
    char target[PATH_MAX];
    ssize_t n = readlink(path(name).c_str(), target, sizeof(target) - 1);
    if (n <= 0) return "";
    target[n] = '\0';
    const char* base = strrchr(target, '/');
    return base ? base + 1 : target;
}

static bool point_link(const char* name, const std::string& slot) {
    std::string tmp = path(std::string(name) + ".new");
    unlink(tmp.c_str());
    if (symlink(("versions/" + slot).c_str(), tmp.c_str()) != 0) return false;
    return rename(tmp.c_str(), path(name).c_str()) == 0;
}

// ── log, time, restart ──────────────────────────────────────────────────────

static void p_log(gov_log_level_t level, const char* tag, const char* fmt, va_list args) {
    char line[512];
    vsnprintf(line, sizeof(line), fmt, args);
    time_t now = time(nullptr);
    struct tm tm;
    localtime_r(&now, &tm);
    fprintf(stderr, "%02d:%02d:%02d %c %s: %s\n", tm.tm_hour, tm.tm_min, tm.tm_sec, "EWID"[level], tag, line);
}

static int64_t p_now_us() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000LL + ts.tv_nsec / 1000;
}

static void p_sleep_ms(uint32_t ms) { usleep((useconds_t)ms * 1000); }

// The process replaces itself: works with or without a service manager
static void p_restart() {
    if (s_on_restart) s_on_restart();
    unlink(path("running").c_str());
    write_file(path("restart_requested"), "1");

    char exe[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof(exe) - 1);
    if (n > 0) {
        exe[n] = '\0';
        // argv is read back from /proc so the new process gets the same arguments
        std::string cmdline;
        read_file("/proc/self/cmdline", &cmdline);
        static char* argv[32];
        int argc = 0;
        for (size_t i = 0; i < cmdline.size() && argc < 31; i += strlen(cmdline.c_str() + i) + 1) {
            argv[argc++] = strdup(cmdline.c_str() + i);
        }
        argv[argc] = nullptr;
        execv(exe, argv);
    }
    _exit(0);
}

// ── threads and locks ───────────────────────────────────────────────────────

struct ThreadArgs { void (*fn)(void*); void* arg; };

static void* thread_main(void* p) {
    ThreadArgs a = *(ThreadArgs*)p;
    delete (ThreadArgs*)p;
    a.fn(a.arg);
    return nullptr;
}

static bool p_thread_start(const char*, uint32_t, int, void (*fn)(void*), void* arg) {
    pthread_t t;
    ThreadArgs* a = new ThreadArgs{fn, arg};
    if (pthread_create(&t, nullptr, thread_main, a) != 0) { delete a; return false; }
    pthread_detach(t);
    return true;
}

static gov_mutex_t p_mutex_create()             { auto* m = new pthread_mutex_t; pthread_mutex_init(m, nullptr); return m; }
static void        p_mutex_lock(gov_mutex_t m)   { pthread_mutex_lock((pthread_mutex_t*)m); }
static void        p_mutex_unlock(gov_mutex_t m) { pthread_mutex_unlock((pthread_mutex_t*)m); }

struct BinSem { pthread_mutex_t m; pthread_cond_t c; bool set; };

static gov_sem_t p_sem_create() {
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

// ── key/value store (one file per key) ──────────────────────────────────────

static bool safe_name(const char* s) {
    if (s == nullptr || s[0] == '\0') return false;
    for (const char* c = s; *c; c++) {
        if (!((*c >= 'a' && *c <= 'z') || (*c >= 'A' && *c <= 'Z') || (*c >= '0' && *c <= '9') || *c == '_' || *c == '-')) return false;
    }
    return true;
}

static std::string kv_path(const char* ns, const char* key) { return path(std::string("kv/") + ns + "/" + key); }

static bool p_kv_init() {
    make_dirs(path("kv"));
    make_dirs(path("versions"));
    return access(s_home.c_str(), W_OK) == 0;
}

static bool p_kv_get_str(const char* ns, const char* key, char* out, size_t len) {
    if (!safe_name(ns) || !safe_name(key)) return false;
    std::string v;
    if (!read_file(kv_path(ns, key), &v)) return false;
    snprintf(out, len, "%s", v.c_str());
    return true;
}

static bool p_kv_set_str(const char* ns, const char* key, const char* value) {
    if (!safe_name(ns) || !safe_name(key)) return false;
    make_dirs(path(std::string("kv/") + ns));
    return write_file(kv_path(ns, key), value);
}

static bool p_kv_get_int(const char* ns, const char* key, int32_t* out) {
    char buf[24];
    if (!p_kv_get_str(ns, key, buf, sizeof(buf))) return false;
    *out = (int32_t)strtol(buf, nullptr, 10);
    return true;
}

static bool p_kv_set_int(const char* ns, const char* key, int32_t value) {
    return p_kv_set_str(ns, key, std::to_string(value).c_str());
}

static bool p_kv_erase(const char* ns, const char* key) {
    if (!safe_name(ns) || !safe_name(key)) return false;
    return unlink(kv_path(ns, key).c_str()) == 0 || errno == ENOENT;
}

// ── network (managed by the system) ─────────────────────────────────────────

// First interface that is up, not loopback, with an IPv4 address
static bool find_iface(char* name, size_t name_len, char* ip, size_t ip_len) {
    struct ifaddrs* list = nullptr;
    if (getifaddrs(&list) != 0) return false;
    bool found = false;
    for (struct ifaddrs* i = list; i != nullptr && !found; i = i->ifa_next) {
        if (i->ifa_addr == nullptr || i->ifa_addr->sa_family != AF_INET) continue;
        if (!(i->ifa_flags & IFF_UP) || (i->ifa_flags & IFF_LOOPBACK)) continue;
        if (name) snprintf(name, name_len, "%s", i->ifa_name);
        if (ip) inet_ntop(AF_INET, &((struct sockaddr_in*)i->ifa_addr)->sin_addr, ip, (socklen_t)ip_len);
        found = true;
    }
    freeifaddrs(list);
    return found;
}

static bool p_net_is_connected() { return find_iface(nullptr, 0, nullptr, 0); }

// The system brings the link up; this only waits for it
static bool p_net_connect(const gov_net_config_t* cfg, void (*progress)(void)) {
    int tries = cfg->max_retries > 0 ? cfg->max_retries : 10;
    for (int i = 0; i < tries * 2; i++) {
        if (p_net_is_connected()) return true;
        if (progress) progress();
        usleep(500000);
    }
    return false;
}

// Signal of a Wi-Fi interface in dBm from /proc/net/wireless; 0 on a wired link
static int wifi_rssi(const char* iface) {
    FILE* f = fopen("/proc/net/wireless", "r");
    if (!f) return 0;
    char line[256];
    size_t len = strlen(iface);
    int rssi = 0;
    while (fgets(line, sizeof(line), f) != nullptr) {
        const char* p = line;
        while (*p == ' ') p++;
        if (strncmp(p, iface, len) != 0 || p[len] != ':') continue;
        unsigned status;
        float link, level;
        if (sscanf(p + len + 1, "%x %f %f", &status, &link, &level) == 3) rssi = (int)level;
        break;
    }
    fclose(f);
    return rssi;
}

static void p_net_info(gov_net_info_t* out) {
    char iface[IF_NAMESIZE] = "";
    if (!find_iface(iface, sizeof(iface), out->ip, sizeof(out->ip))) return;
    std::string mac;
    if (read_file(std::string("/sys/class/net/") + iface + "/address", &mac)) {
        while (!mac.empty() && (mac.back() == '\n' || mac.back() == ' ')) mac.pop_back();
        for (auto& c : mac) c = (char)toupper((unsigned char)c);
        snprintf(out->mac, sizeof(out->mac), "%s", mac.c_str());
    }
    // the interface name stands in for the SSID in the device status
    snprintf(out->ssid, sizeof(out->ssid), "%s", iface);
    out->rssi = wifi_rssi(iface);
}

// CPU temperature: a known hwmon driver first (PCs, Raspberry Pi), then the first thermal zone
static bool read_millidegrees(const std::string& file, float* out) {
    std::string value;
    if (!read_file(file, &value) || value.empty()) return false;
    char* end = nullptr;
    long milli = strtol(value.c_str(), &end, 10);
    if (end == value.c_str()) return false;
    *out = milli / 1000.0f;
    return true;
}

static bool p_read_temp_c(float* out) {
    static const char* kCpuDrivers[] = { "k10temp", "coretemp", "zenpower", "cpu_thermal", "soc_thermal" };
    for (int i = 0; i < 32; i++) {
        std::string dir = "/sys/class/hwmon/hwmon" + std::to_string(i);
        std::string name;
        if (!read_file(dir + "/name", &name)) continue;
        while (!name.empty() && (name.back() == '\n' || name.back() == ' ')) name.pop_back();
        for (const char* driver : kCpuDrivers) {
            if (name == driver && read_millidegrees(dir + "/temp1_input", out)) return true;
        }
    }
    return read_millidegrees("/sys/class/thermal/thermal_zone0/temp", out);
}

static const char* p_net_fail_reason() { return "no network interface with an address"; }

// ── MQTT (libmosquitto) ─────────────────────────────────────────────────────

static struct mosquitto*   s_mosq = nullptr;
static gov_mqtt_event_cb_t s_mqtt_cb = nullptr;
static std::atomic<bool>   s_mqtt_run{false};
static std::atomic<bool>   s_mqtt_linked{false};   // socket open, loop may run
static std::string         s_host;
static int                 s_port = 1883;
static bool                s_tls = false;

static void emit(gov_mqtt_event_id_t id, int msg_id = 0, int rc = -1) {
    gov_mqtt_event_t ev = {};
    ev.id = id;
    ev.msg_id = msg_id;
    ev.connect_rc = rc;
    if (s_mqtt_cb) s_mqtt_cb(&ev);
}

static void on_connect(struct mosquitto*, void*, int rc) {
    if (rc == 0) emit(GOV_MQTT_CONNECTED);
    else         emit(GOV_MQTT_ERROR, 0, rc);
}

static void on_disconnect(struct mosquitto*, void*, int) {
    s_mqtt_linked = false;
    emit(GOV_MQTT_DISCONNECTED);
}

static void on_publish(struct mosquitto*, void*, int mid) { emit(GOV_MQTT_PUBLISHED, mid); }

static void on_message(struct mosquitto*, void*, const struct mosquitto_message* m) {
    gov_mqtt_event_t ev = {};
    ev.id = GOV_MQTT_DATA;
    ev.topic = m->topic;                    ev.topic_len = strlen(m->topic);
    ev.data  = (const char*)m->payload;     ev.data_len  = (size_t)m->payloadlen;
    if (s_mqtt_cb) s_mqtt_cb(&ev);
}

// Own loop instead of mosquitto_loop_start(): that one reconnects by itself,
// and the core must fetch a fresh token before every reconnection
static void* mqtt_loop(void*) {
    while (s_mqtt_run) {
        if (!s_mqtt_linked) { usleep(100000); continue; }
        int rc = mosquitto_loop(s_mosq, 200, 1);
        if (rc != MOSQ_ERR_SUCCESS && s_mqtt_linked) {
            s_mqtt_linked = false;
            emit(GOV_MQTT_DISCONNECTED);
        }
    }
    return nullptr;
}

// mqtt://host:port, mqtts://host:port
static bool parse_uri(const char* uri) {
    std::string u = uri ? uri : "";
    size_t scheme = u.find("://");
    if (scheme == std::string::npos) return false;
    std::string proto = u.substr(0, scheme);
    s_tls  = proto == "mqtts" || proto == "ssl";
    s_port = s_tls ? 8883 : 1883;
    std::string rest = u.substr(scheme + 3);
    size_t slash = rest.find('/');
    if (slash != std::string::npos) rest = rest.substr(0, slash);
    size_t colon = rest.rfind(':');
    if (colon != std::string::npos) {
        s_port = atoi(rest.c_str() + colon + 1);
        rest = rest.substr(0, colon);
    }
    s_host = rest;
    return !s_host.empty();
}

static bool mqtt_connect(const gov_mqtt_config_t* cfg) {
    if (cfg->username && cfg->username[0]) {
        mosquitto_username_pw_set(s_mosq, cfg->username, cfg->password);
    }
    int rc = mosquitto_connect(s_mosq, s_host.c_str(), s_port, 60);
    if (rc != MOSQ_ERR_SUCCESS) {
        emit(GOV_MQTT_DISCONNECTED);
        return false;
    }
    s_mqtt_linked = true;
    return true;
}

static bool p_mqtt_start(const gov_mqtt_config_t* cfg, gov_mqtt_event_cb_t cb) {
    if (s_mosq != nullptr) return true;
    if (!parse_uri(cfg->uri)) return false;

    mosquitto_lib_init();
    s_mosq = mosquitto_new(cfg->client_id, !cfg->keep_session, nullptr);
    if (s_mosq == nullptr) return false;
    mosquitto_threaded_set(s_mosq, true);
    s_mqtt_cb = cb;
    mosquitto_connect_callback_set(s_mosq, on_connect);
    mosquitto_disconnect_callback_set(s_mosq, on_disconnect);
    mosquitto_publish_callback_set(s_mosq, on_publish);
    mosquitto_message_callback_set(s_mosq, on_message);
    if (s_tls) {
        // ca_pem NULL = the system CA store
        mosquitto_tls_set(s_mosq, nullptr, "/etc/ssl/certs", nullptr, nullptr, nullptr);
    }

    s_mqtt_run = true;
    pthread_t t;
    pthread_create(&t, nullptr, mqtt_loop, nullptr);
    pthread_detach(t);

    // a refused first connection is reported as DISCONNECTED: the core retries
    mqtt_connect(cfg);
    return true;
}

static bool p_mqtt_reconnect(const gov_mqtt_config_t* cfg) {
    if (s_mosq == nullptr) return false;
    if (s_mqtt_linked) { s_mqtt_linked = false; mosquitto_disconnect(s_mosq); }
    return mqtt_connect(cfg);
}

static void p_mqtt_disconnect() {
    if (s_mosq == nullptr) return;
    mosquitto_disconnect(s_mosq);
    // the loop delivers on_disconnect; if the socket is already gone, report it here
    if (!s_mqtt_linked) emit(GOV_MQTT_DISCONNECTED);
}

static int p_mqtt_publish(const char* topic, const uint8_t* data, size_t len, int qos) {
    if (s_mosq == nullptr) return -1;
    int mid = 0;
    if (mosquitto_publish(s_mosq, &mid, topic, (int)len, data, qos, false) != MOSQ_ERR_SUCCESS) return -1;
    return mid;
}

static int p_mqtt_subscribe(const char* topic, int qos) {
    if (s_mosq == nullptr) return -1;
    int mid = 0;
    if (mosquitto_subscribe(s_mosq, &mid, topic, qos) != MOSQ_ERR_SUCCESS) return -1;
    return mid;
}

static void p_mqtt_stop() {
    if (s_mosq == nullptr) return;
    s_mqtt_run = false;
    s_mqtt_linked = false;
    mosquitto_disconnect(s_mosq);
    usleep(300000);
    mosquitto_destroy(s_mosq);
    s_mosq = nullptr;
}

// ── HTTP (libcurl) ──────────────────────────────────────────────────────────

struct BodySink { gov_http_body_cb_t cb; void* ctx; };

static size_t on_http_body(char* data, size_t size, size_t n, void* user) {
    BodySink* s = (BodySink*)user;
    if (s->cb) s->cb(data, size * n, s->ctx);
    return size * n;
}

static bool p_http_request(const gov_http_request_t* req, gov_http_body_cb_t on_body, void* ctx,
                           int* status_out, char* err, size_t err_len) {
    CURL* c = curl_easy_init();
    if (!c) { snprintf(err, err_len, "curl init failed"); return false; }

    BodySink sink = { on_body, ctx };
    struct curl_slist* headers = nullptr;
    if (req->content_type)  headers = curl_slist_append(headers, (std::string("Content-Type: ") + req->content_type).c_str());
    if (req->authorization) headers = curl_slist_append(headers, (std::string("Authorization: ") + req->authorization).c_str());

    curl_easy_setopt(c, CURLOPT_URL, req->url);
    curl_easy_setopt(c, CURLOPT_TIMEOUT_MS, (long)(req->timeout_ms > 0 ? req->timeout_ms : 10000));
    curl_easy_setopt(c, CURLOPT_NOSIGNAL, 1L);
    curl_easy_setopt(c, CURLOPT_WRITEFUNCTION, on_http_body);
    curl_easy_setopt(c, CURLOPT_WRITEDATA, &sink);
    if (headers) curl_easy_setopt(c, CURLOPT_HTTPHEADER, headers);
    if (strcmp(req->method, "POST") == 0) {
        curl_easy_setopt(c, CURLOPT_POSTFIELDS, req->body ? req->body : "");
        curl_easy_setopt(c, CURLOPT_POSTFIELDSIZE, (long)req->body_len);
    }

    CURLcode rc = curl_easy_perform(c);
    bool ok = rc == CURLE_OK;
    if (ok) {
        long status = 0;
        curl_easy_getinfo(c, CURLINFO_RESPONSE_CODE, &status);
        *status_out = (int)status;
    } else {
        snprintf(err, err_len, "%s", curl_easy_strerror(rc));
    }
    curl_slist_free_all(headers);
    curl_easy_cleanup(c);
    return ok;
}

// ── application update (slots in folders) ───────────────────────────────────

struct Download { FILE* f; const gov_ota_progress_t* progress; };

static size_t on_download(char* data, size_t size, size_t n, void* user) {
    Download* d = (Download*)user;
    if (d->progress && d->progress->on_progress) d->progress->on_progress();
    return fwrite(data, size, n, d->f) * size;
}

static bool ota_download(const char* url, const gov_ota_progress_t* progress, char* err, size_t err_len) {
    char slot[32];
    snprintf(slot, sizeof(slot), "v%lld", (long long)time(nullptr));
    std::string dir  = path(std::string("versions/") + slot);
    std::string file = dir + "/app";
    make_dirs(dir);

    FILE* f = create_private(file);
    if (!f) { snprintf(err, err_len, "cannot write %s: %s", file.c_str(), strerror(errno)); return false; }

    CURL* c = curl_easy_init();
    if (!c) { fclose(f); snprintf(err, err_len, "curl init failed"); return false; }
    Download d = { f, progress };
    curl_easy_setopt(c, CURLOPT_URL, url);
    curl_easy_setopt(c, CURLOPT_FOLLOWLOCATION, 1L);
    curl_easy_setopt(c, CURLOPT_FAILONERROR, 1L);
    curl_easy_setopt(c, CURLOPT_NOSIGNAL, 1L);
    curl_easy_setopt(c, CURLOPT_CONNECTTIMEOUT, 10L);
    curl_easy_setopt(c, CURLOPT_LOW_SPEED_LIMIT, 1L);
    curl_easy_setopt(c, CURLOPT_LOW_SPEED_TIME, 30L);
    curl_easy_setopt(c, CURLOPT_WRITEFUNCTION, on_download);
    curl_easy_setopt(c, CURLOPT_WRITEDATA, &d);

    if (progress && progress->on_begin) progress->on_begin();
    CURLcode rc = curl_easy_perform(c);
    curl_easy_cleanup(c);
    bool written = fflush(f) == 0;
    fsync(fileno(f));
    long size = ftell(f);
    fclose(f);

    if (rc != CURLE_OK || !written || size <= 0) {
        snprintf(err, err_len, "Download failed: %s", rc != CURLE_OK ? curl_easy_strerror(rc) : "empty file");
        unlink(file.c_str());
        rmdir(dir.c_str());
        return false;
    }
    chmod(file.c_str(), 0755);

    std::string running = link_slot("current");
    if (!running.empty()) point_link("previous", running);
    if (!point_link("current", slot)) {
        snprintf(err, err_len, "cannot switch to the new version: %s", strerror(errno));
        return false;
    }
    write_file(path("pending"), "0");
    return true;
}

static bool ota_pending_verify() { return exists(path("pending")); }

static bool ota_mark_valid() {
    unlink(path("pending").c_str());
    return true;
}

static bool ota_can_rollback() {
    std::string prev = link_slot("previous");
    return !prev.empty() && exists(path("versions/" + prev + "/app"));
}

// Goes back to the previous slot and records which one was dropped
static bool revert_to_previous() {
    std::string bad  = link_slot("current");
    std::string prev = link_slot("previous");
    if (prev.empty() || !point_link("current", prev)) return false;
    unlink(path("previous").c_str());
    unlink(path("pending").c_str());
    write_file(path("last_invalid"), bad);
    return true;
}

static void ota_mark_invalid_and_restart() {
    if (revert_to_previous()) p_restart();
}

static bool ota_last_invalid_slot(char* label, size_t len) {
    std::string bad;
    if (!read_file(path("last_invalid"), &bad) || bad.empty()) return false;
    snprintf(label, len, "%s", bad.c_str());
    return true;
}

// Commanded rollback: the two slots trade places
static bool ota_select_previous(char* err, size_t err_len) {
    std::string cur  = link_slot("current");
    std::string prev = link_slot("previous");
    if (prev.empty() || !exists(path("versions/" + prev + "/app"))) {
        snprintf(err, err_len, "no previous version on disk");
        return false;
    }
    if (!point_link("current", prev) || !point_link("previous", cur)) {
        snprintf(err, err_len, "%s", strerror(errno));
        return false;
    }
    return true;
}

static bool ota_running_slot(char* label, size_t len) {
    std::string cur = link_slot("current");
    if (cur.empty()) return false;
    snprintf(label, len, "%s", cur.c_str());
    return true;
}

static const gov_ota_port_t s_ota = {
    ota_download, ota_pending_verify, ota_mark_valid, ota_can_rollback,
    ota_mark_invalid_and_restart, ota_last_invalid_slot, ota_select_previous, ota_running_slot,
};

// ── start-up bookkeeping ────────────────────────────────────────────────────

static gov_reset_reason_t s_reset = GOV_RESET_POWERON;

static gov_reset_reason_t p_reset_reason() { return s_reset; }

void gov_port_linux_boot_check(void) {
    p_kv_init();

    // "running" left behind = the last run did not end through restart()
    if (exists(path("restart_requested")))      s_reset = GOV_RESET_SW;
    else if (exists(path("running")))           s_reset = GOV_RESET_PANIC;
    else                                        s_reset = GOV_RESET_POWERON;
    unlink(path("restart_requested").c_str());
    write_file(path("running"), "1");

    if (!exists(path("pending"))) return;
    std::string count;
    read_file(path("pending"), &count);
    int starts = atoi(count.c_str()) + 1;
    if (starts > MAX_PENDING_STARTS && ota_can_rollback()) {
        fprintf(stderr, "update never validated after %d starts: back to the previous version\n", starts - 1);
        revert_to_previous();
        return;
    }
    write_file(path("pending"), std::to_string(starts));
}

const char* gov_port_linux_app_path(void) {
    static std::string app;
    std::string cur = link_slot("current");
    app = cur.empty() ? "" : path("versions/" + cur + "/app");
    return app.c_str();
}

void gov_port_linux_on_restart(void (*fn)(void)) { s_on_restart = fn; }

const gov_port_t* gov_port_linux(const char* home) {
    static gov_port_t port;
    if (home && home[0]) s_home = home;
    curl_global_init(CURL_GLOBAL_DEFAULT);

    port = {};
    port.log = p_log;
    port.now_us = p_now_us;
    port.sleep_ms = p_sleep_ms;
    port.restart = p_restart;
    port.thread_start = p_thread_start;
    port.mutex_create = p_mutex_create;
    port.mutex_lock = p_mutex_lock;
    port.mutex_unlock = p_mutex_unlock;
    port.sem_create = p_sem_create;
    port.sem_take = p_sem_take;
    port.sem_give = p_sem_give;
    port.kv_init = p_kv_init;
    port.kv_get_str = p_kv_get_str;
    port.kv_set_str = p_kv_set_str;
    port.kv_get_int = p_kv_get_int;
    port.kv_set_int = p_kv_set_int;
    port.kv_erase = p_kv_erase;
    port.net_connect = p_net_connect;
    port.net_is_connected = p_net_is_connected;
    port.net_info = p_net_info;
    port.mqtt_start = p_mqtt_start;
    port.mqtt_reconnect = p_mqtt_reconnect;
    port.mqtt_disconnect = p_mqtt_disconnect;
    port.mqtt_publish = p_mqtt_publish;
    port.mqtt_subscribe = p_mqtt_subscribe;
    port.mqtt_stop = p_mqtt_stop;

    port.http_request = p_http_request;
    port.ota = &s_ota;
    port.reset_reason = p_reset_reason;
    port.net_fail_reason = p_net_fail_reason;
    port.read_temp_c = p_read_temp_c;
    // deep sleep, watchdog, clock and NTP stay NULL: the system owns them
    return &port;
}
