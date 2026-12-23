#pragma once

#include <string>
#include "gov_port.h"

// Network link of the device, whatever the port uses for it (WiFi, Ethernet...)
namespace NetManager {

bool connect(const char* ssid, const char* password, int max_retries, void (*progress)(void));
bool isConnected();
bool gaveUp();          // link lost and the driver stopped retrying it
void stop();
gov_net_info_t info();
std::string getSSID();
std::string getMacAddress();
const char* failReason();

}  // namespace NetManager
