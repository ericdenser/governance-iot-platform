#pragma once

#include <string>

// Platform address: the one stored by the install package or by PLATFORM_SET, else the one of the build.
class Platform {
public:
    static void load();   // after the NVS is open
    static const char* mqttUri();
    static const char* keycloakUrl();
    static const char* realm();
    static std::string activationUrl();
};
