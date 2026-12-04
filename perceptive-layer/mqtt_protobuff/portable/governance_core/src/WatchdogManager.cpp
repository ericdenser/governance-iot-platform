#include "WatchdogManager.h"
#include "gov_rt.h"

static const char* TAG = "WatchdogManager";

void WatchdogManager::init(int timeout_ms, bool /*panic*/) {
    if (!gov::port().wdt_init) {
        GLOGW(TAG, "Hardware sem watchdog: travamentos nao reiniciam o device.");
        return;
    }
    gov::port().wdt_init((uint32_t)timeout_ms);
    GLOGI(TAG, "Watchdog started: %d ms", timeout_ms);
}

void WatchdogManager::addToCurrentTask()      { gov::wdt_add(); }
void WatchdogManager::removeFromCurrentTask() { gov::wdt_remove(); }
void WatchdogManager::reset()                 { gov::wdt_feed(); }
