#pragma once

#include "gov_port.h"

#ifdef __cplusplus
extern "C" {
#endif

// Port for Linux boards (Raspberry Pi and similar). home is the state directory:
//   home/kv/<namespace>/<key>     persistent values
//   home/versions/<slot>/app      one downloaded application per slot
//   home/current -> versions/..   the slot in use;  home/previous -> the rollback slot
const gov_port_t* gov_port_linux(const char* home);

// Call once at start, before the core: undoes an update that keeps failing to
// start (what a bootloader does on a microcontroller).
void gov_port_linux_boot_check(void);

// Path of the application of the slot in use ("" when none was installed yet)
const char* gov_port_linux_app_path(void);

// Called before the process restarts or is replaced (stop child processes there)
void gov_port_linux_on_restart(void (*fn)(void));

#ifdef __cplusplus
}
#endif
