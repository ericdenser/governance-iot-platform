#include "NetManager.h"
#include "gov_rt.h"

namespace NetManager {

bool connect(const char* ssid, const char* password, int max_retries, void (*progress)(void)) {
    gov_net_config_t cfg = {};
    cfg.ssid        = ssid;
    cfg.password    = password;
    cfg.max_retries = max_retries;
    return gov::port().net_connect(&cfg, progress);
}

bool isConnected() { return gov::port().net_is_connected(); }

bool gaveUp() { return gov::port().net_gave_up && gov::port().net_gave_up(); }

void stop() { if (gov::port().net_stop) gov::port().net_stop(); }

gov_net_info_t info() {
    gov_net_info_t i = {};
    gov::port().net_info(&i);
    return i;
}

std::string getSSID()       { return info().ssid; }
std::string getMacAddress() { return info().mac; }

const char* failReason() {
    return gov::port().net_fail_reason ? gov::port().net_fail_reason() : "unknown";
}

}  // namespace NetManager
