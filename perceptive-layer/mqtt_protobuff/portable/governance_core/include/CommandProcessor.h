#ifndef COMMANDPROCESSOR_H
#define COMMANDPROCESSOR_H

#include <string>

enum class CommandType {
    UPDATE,
    DEEP_SLEEP,
    REBOOT,
    FIRMWARE_ROLLBACK,
    WIFI_SET,
    WIFI_SWITCH,
    PLATFORM_SET,
    UNKNOWN
};

class CommandProcessor {
public:

    static bool manage(const std::string& payload);

    // true once after a command that completes without a restart (cleared on read)
    static bool takeCompletedNow();

};

#endif