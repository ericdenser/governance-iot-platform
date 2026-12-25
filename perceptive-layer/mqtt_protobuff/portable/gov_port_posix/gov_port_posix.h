#pragma once

// Port for a PC (pthread + in-memory storage). Network, broker, HTTP and firmware
// slots are simulated so the core can run in tests without a board.

#include <atomic>
#include <functional>
#include <map>
#include <set>
#include <string>
#include <vector>
#include "gov_port.h"

namespace posix_port {

// A plain field the scenario and the core threads touch without a lock
template <typename T> struct Shared {
    std::atomic<T> v;
    Shared(T x = T()) : v(x) {}
    Shared(const Shared& o) : v(o.v.load()) {}
    Shared& operator=(const Shared& o) { v = o.v.load(); return *this; }
    Shared& operator=(T x) { v = x; return *this; }
    operator T() const { return v.load(); }
    T operator++()    { return ++v; }
    T operator++(int) { return v++; }
    T operator--(int) { return v--; }
};

struct Published {
    std::string topic;
    std::string data;
    int         qos;
};

struct Sim {
    // which optional features this "hardware" has
    bool has_http = true, has_ota = true, has_deep_sleep = true, has_wdt = true,
         has_clock = true, has_ntp = true, has_reset_reason = true, has_temp = false,
         has_psram = true;                           // external RAM: the telemetry buffer gets its configured size
    float temp_c = 40.0f;                            // what the on-chip sensor reads

    std::map<std::string, std::string> kv;          // "ns/key" -> value
    Shared<bool> net_up = true;
    std::set<std::string>    ssids_down;             // networks that never connect
    std::vector<std::string> net_ssids_tried;        // every net_connect() SSID, in order
    std::string              connected_ssid;         // network of the last successful net_connect()
    Shared<bool>                     net_gave_up = false;    // link lost and the driver stopped retrying
    Shared<bool> broker_up = true;
    Shared<bool> kc_up = true;                               // Keycloak answers the token request (503 otherwise)
    Shared<int>  token_requests = 0;                         // token requests that reached Keycloak
    Shared<int>  token_ttl_s = 300;
    gov_reset_reason_t reset = GOV_RESET_POWERON;

    std::vector<Published>   published;
    std::vector<std::string> subscriptions;
    std::vector<std::string> log;
    Shared<int>  http_requests = 0;
    Shared<int>  restarts = 0;
    Shared<long> deep_sleep_s = -1;                          // last deep_sleep() request
    std::string ota_downloaded_url;
    Shared<bool> ota_pending_verify = false;
    Shared<bool> ota_marked_valid = false;
    Shared<int>  ota_download_ms = 0;                        // how long a download takes
    Shared<int>  ota_running = 0;                            // downloads in progress now
    Shared<int>  ota_max_parallel = 0;                       // most downloads ever in progress at once
    std::map<std::string, int64_t> wdt_fed_us;      // watched thread name -> last feed (monotonic us)
    std::vector<std::string> sync_created_by;        // thread that created each mutex/semaphore
    Shared<bool> clock_valid = true;                         // false: the wall clock reads 1970 + uptime, like a board never set
    Shared<bool> ntp_ok = true;                              // NTP answers (and sets the clock)

    // Second copy of the identity (partition gov_id); kv_broken = the main store does not open until it is erased
    bool has_identity = false;
    Shared<bool> kv_broken = false;
    Shared<int>  kv_resets = 0;
    std::map<std::string, std::string> identity;

    // Platform address in use
    std::set<std::string> hosts_down;                // a URL containing one of these does not answer
    std::vector<std::string> token_urls;             // every token request, in order
    std::vector<std::string> mqtt_uris;              // every connection attempt, in order
    Shared<bool> secret_ok = true;                           // false: Keycloak answers 401

    // Flash region for the telemetry buffer; it outlives a simulated reboot (a new FlashRing over it)
    bool has_tlm_store = false;
    std::vector<uint8_t> tlm;                        // sized on first use, erased = 0xFF
    size_t tlm_size = 64 * 1024;
    Shared<long>   tlm_cut_after = -1;                       // power cut: bytes still written before every write fails
};

// Monotonic clock the simulated watchdog uses
int64_t now_us();

Sim& sim();

// The simulated flash region, as the core sees it
const gov_flash_store_t* tlm_store();
void reset_sim();
const gov_port_t* get();

// Hold it while reading a list, map or string of sim(): the core threads keep writing them
struct SimLock {
    SimLock();
    ~SimLock();
    SimLock(const SimLock&) = delete;
    SimLock& operator=(const SimLock&) = delete;
};

// Broker goes away: the client sees a disconnect and reconnects fail until broker_up is set again
void broker_drop();

// The network in use disappears and the driver gives up on it
void net_drop();

// Delivers a message as if the broker had sent it
void broker_send(const std::string& topic, const std::string& payload);

void kv_set(const std::string& ns, const std::string& key, const std::string& value);
std::string kv_get(const std::string& ns, const std::string& key);

// Waits until cond() holds; false on timeout
bool wait_for(const std::function<bool()>& cond, int timeout_ms);

}  // namespace posix_port
