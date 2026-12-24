#pragma once

// Second copy of what makes a device reachable (identity, networks, platform address), kept outside the main store.
// No dependency besides the function table, so the ESP32 provisioning firmware builds this same file.

#include <stdbool.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    // Opens the main store without ever erasing it; false = it cannot be read
    bool (*open_main)(void);
    // Erases the main store and opens it empty
    bool (*reset_main)(void);
    bool (*main_get)(const char* ns, const char* key, char* out, size_t len);
    bool (*main_set)(const char* ns, const char* key, const char* value);

    // Opens the place of the copy; may_erase = an unreadable one can be wiped. false = no copy on this board
    bool (*open_copy)(bool may_erase);
    bool (*copy_get)(const char* key, char* out, size_t len);
    bool (*copy_set)(const char* key, const char* value);
} gov_identity_io_t;

typedef enum {
    GOV_IDENTITY_MAIN,         // the main store is in charge
    GOV_IDENTITY_RESTORED,     // it was unreadable or incomplete and came back from the copy
    GOV_IDENTITY_MISSING,      // the main store opens, but there is no identity in it nor in the copy
    GOV_IDENTITY_UNREADABLE,   // the main store does not open and there is no copy: nothing was erased
} gov_identity_result_t;

// Opens the main store at boot, bringing the identity back from the copy when needed
gov_identity_result_t gov_identity_open(const gov_identity_io_t* io);

// Updates the copy when the main store is complete and differs from it. true = the copy is up to date
bool gov_identity_sync(const gov_identity_io_t* io);

#define GOV_PLATFORM_VALUE_MAX 201

typedef struct {
    char mqtt_uri[GOV_PLATFORM_VALUE_MAX];
    char keycloak_url[GOV_PLATFORM_VALUE_MAX];
    char realm[GOV_PLATFORM_VALUE_MAX];
} gov_platform_t;

// crypto_store/plat_switch, the steps of PLATFORM_SET
enum {
    GOV_PLATFORM_IDLE = 0, GOV_PLATFORM_REQUESTED = 1, GOV_PLATFORM_TRYING = 2,
    GOV_PLATFORM_NO_TOKEN = 3, GOV_PLATFORM_NO_BROKER = 4, GOV_PLATFORM_COMMITTING = 5,
};

// Address stored by the install package or by PLATFORM_SET. false = none, use the compiled one.
// candidate = the address under test (plat2_*) instead of the one in use
bool gov_platform_load(bool (*get)(const char* ns, const char* key, char* out, size_t len), bool candidate, gov_platform_t* out);

#ifdef __cplusplus
}
#endif
