#pragma once

// Internal helpers over the port (logging, time, locks, storage)

#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <string>
#include "gov_port.h"
#include "gov_config.h"

namespace gov {

const gov_port_t&   port();
const gov_config_t& config();
void                bind(const gov_port_t* port, const gov_config_t* cfg);
bool                bound();

void logf(gov_log_level_t level, const char* tag, const char* fmt, ...) __attribute__((format(printf, 3, 4)));

inline int64_t now_us()              { return port().now_us(); }
inline void    sleep_ms(uint32_t ms) { port().sleep_ms(ms); }

bool start_thread(const char* name, uint32_t stack_bytes, int priority, void (*fn)(void*), void* arg);

// Locks are created when the port is bound, before any core thread runs (never on first use)
class Mutex {
public:
    Mutex();
    Mutex(const Mutex&) = delete;
    Mutex& operator=(const Mutex&) = delete;
    void lock();
    void unlock();
private:
    friend void bind(const gov_port_t*, const gov_config_t*);
    gov_mutex_t h_ = nullptr;
    Mutex*      next_ = nullptr;
};

struct Lock {
    explicit Lock(Mutex& m) : m_(m) { m_.lock(); }
    ~Lock() { m_.unlock(); }
    Mutex& m_;
};

class Sem {
public:
    Sem();
    Sem(const Sem&) = delete;
    Sem& operator=(const Sem&) = delete;
    bool take(uint32_t timeout_ms);
    void give();
private:
    friend void bind(const gov_port_t*, const gov_config_t*);
    gov_sem_t h_ = nullptr;
    Sem*      next_ = nullptr;
};

namespace kv {
std::string get_str(const char* ns, const char* key);
bool        get_str(const char* ns, const char* key, char* out, size_t len);
bool        set_str(const char* ns, const char* key, const char* value);
int32_t     get_int(const char* ns, const char* key, int32_t fallback);
bool        set_int(const char* ns, const char* key, int32_t value);
void        erase(const char* ns, const char* key);
}  // namespace kv

// Watchdog and wall clock are optional in the port: these are no-ops without them
void wdt_add();
void wdt_remove();
void wdt_feed();

const char* reset_reason_str(gov_reset_reason_t r);
gov_reset_reason_t reset_reason();

}  // namespace gov

#define GLOGE(tag, fmt, ...) gov::logf(GOV_LOG_ERROR, tag, fmt, ##__VA_ARGS__)
#define GLOGW(tag, fmt, ...) gov::logf(GOV_LOG_WARN,  tag, fmt, ##__VA_ARGS__)
#define GLOGI(tag, fmt, ...) gov::logf(GOV_LOG_INFO,  tag, fmt, ##__VA_ARGS__)
#define GLOGD(tag, fmt, ...) gov::logf(GOV_LOG_DEBUG, tag, fmt, ##__VA_ARGS__)
