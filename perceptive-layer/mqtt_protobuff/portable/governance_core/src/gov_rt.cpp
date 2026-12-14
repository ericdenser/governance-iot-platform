#include "gov_rt.h"

#include <stdio.h>

namespace gov {

static const gov_port_t*   s_port = nullptr;
static const gov_config_t* s_cfg  = nullptr;
static Mutex*              s_mutexes = nullptr;   // constructed before bind, created in bind
static Sem*                s_sems    = nullptr;

const gov_port_t&   port()   { return *s_port; }
const gov_config_t& config() { return *s_cfg; }
bool                bound()  { return s_port != nullptr; }

void bind(const gov_port_t* p, const gov_config_t* cfg) {
    s_port = p;
    s_cfg  = cfg;
    for (Mutex* m = s_mutexes; m; m = m->next_) if (!m->h_) m->h_ = p->mutex_create();
    for (Sem* s = s_sems; s; s = s->next_)      if (!s->h_) s->h_ = p->sem_create();
}

void logf(gov_log_level_t level, const char* tag, const char* fmt, ...) {
    va_list args;
    va_start(args, fmt);
    if (s_port && s_port->log) {
        s_port->log(level, tag, fmt, args);
    } else {
        // before the port is bound (sensor registration)
        fprintf(stderr, "[%s] ", tag);
        vfprintf(stderr, fmt, args);
        fputc('\n', stderr);
    }
    va_end(args);
}

bool start_thread(const char* name, uint32_t stack_bytes, int priority, void (*fn)(void*), void* arg) {
    return port().thread_start(name, stack_bytes, priority, fn, arg);
}

// Static objects run this before main (one thread); anything built after bind gets its handle here
Mutex::Mutex() {
    if (bound()) { h_ = port().mutex_create(); return; }
    next_ = s_mutexes;
    s_mutexes = this;
}

void Mutex::lock()   { port().mutex_lock(h_); }
void Mutex::unlock() { port().mutex_unlock(h_); }

Sem::Sem() {
    if (bound()) { h_ = port().sem_create(); return; }
    next_ = s_sems;
    s_sems = this;
}

bool Sem::take(uint32_t timeout_ms) { return port().sem_take(h_, timeout_ms); }
void Sem::give()                    { port().sem_give(h_); }

namespace kv {

bool get_str(const char* ns, const char* key, char* out, size_t len) {
    if (len == 0) return false;
    out[0] = '\0';
    return port().kv_get_str(ns, key, out, len);
}

std::string get_str(const char* ns, const char* key) {
    char buf[256];
    return get_str(ns, key, buf, sizeof(buf)) ? std::string(buf) : std::string();
}

bool set_str(const char* ns, const char* key, const char* value) { return port().kv_set_str(ns, key, value); }

int32_t get_int(const char* ns, const char* key, int32_t fallback) {
    int32_t v = fallback;
    return port().kv_get_int(ns, key, &v) ? v : fallback;
}

bool set_int(const char* ns, const char* key, int32_t value) { return port().kv_set_int(ns, key, value); }

void erase(const char* ns, const char* key) { port().kv_erase(ns, key); }

}  // namespace kv

void wdt_add()    { if (port().wdt_add)    port().wdt_add(); }
void wdt_remove() { if (port().wdt_remove) port().wdt_remove(); }
void wdt_feed()   { if (port().wdt_feed)   port().wdt_feed(); }

gov_reset_reason_t reset_reason() {
    return port().reset_reason ? port().reset_reason() : GOV_RESET_UNKNOWN;
}

const char* reset_reason_str(gov_reset_reason_t r) {
    switch (r) {
        case GOV_RESET_TASK_WDT:  return "TASK_WDT";
        case GOV_RESET_INT_WDT:   return "INT_WDT";
        case GOV_RESET_WDT:       return "WDT";
        case GOV_RESET_PANIC:     return "PANIC";
        case GOV_RESET_BROWNOUT:  return "BROWNOUT";
        case GOV_RESET_POWERON:   return "POWERON";
        case GOV_RESET_SW:        return "SW";
        case GOV_RESET_DEEPSLEEP: return "DEEPSLEEP";
        default:                  return "OTHER";
    }
}

}  // namespace gov
