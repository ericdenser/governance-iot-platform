#pragma once

#include "gov_port.h"
#include "gov_config.h"

#ifdef __cplusplus
extern "C" {
#endif

// ESP-IDF implementation of the hardware port
const gov_port_t* gov_port_esp32(void);

// Core settings taken from menuconfig (menu Governance IoT)
void gov_config_from_kconfig(gov_config_t* cfg);

#ifdef __cplusplus
}
#endif
