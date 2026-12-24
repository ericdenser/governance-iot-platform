#pragma once

#include "gov_identity.h"

// Main store = default NVS partition; copy = NVS partition "gov_id" (absent in older tables: no copy).
// Shared by the ESP32 port and the provisioning firmware.
const gov_identity_io_t* gov_identity_nvs(void);
