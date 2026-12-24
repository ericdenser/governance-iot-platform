#include "gov_identity.h"

#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define VALUE_MAX 256

struct Field { const char* ns; const char* key; };

// device_id goes last: a restore cut by a power loss leaves the main store without it, so the next boot restores again
static const Field FIELDS[] = {
    {"crypto_store", "client_id"},  {"crypto_store", "client_secret"},
    {"crypto_store", "wifi_ssid"},  {"crypto_store", "wifi_pass"},
    {"crypto_store", "wifi2_ssid"}, {"crypto_store", "wifi2_pass"},
    {"crypto_store", "plat_mqtt"},  {"crypto_store", "plat_kc"}, {"crypto_store", "plat_realm"},
    {"main_store",   "fw_version"}, {"main_store",   "fw_sha"},
    {"crypto_store", "device_id"},
};

static uint32_t crc_add(uint32_t crc, const char* text) {
    crc = ~crc;
    const uint8_t* p = (const uint8_t*)text;
    size_t n = strlen(text) + 1;                 // the terminator separates the values
    while (n--) {
        crc ^= *p++;
        for (int k = 0; k < 8; k++) crc = (crc >> 1) ^ (0xEDB88320u & (0u - (crc & 1u)));
    }
    return ~crc;
}

static void main_value(const gov_identity_io_t* io, const Field& f, char* out) {
    if (!io->main_get(f.ns, f.key, out, VALUE_MAX)) out[0] = '\0';
}

static void copy_value(const gov_identity_io_t* io, const char* key, char* out) {
    if (!io->copy_get(key, out, VALUE_MAX)) out[0] = '\0';
}

static bool main_has(const gov_identity_io_t* io, const char* key) {
    char v[VALUE_MAX];
    main_value(io, {"crypto_store", key}, v);
    return v[0] != '\0';
}

static bool main_complete(const gov_identity_io_t* io) {
    return main_has(io, "device_id") && main_has(io, "client_id") && main_has(io, "client_secret") && main_has(io, "wifi_ssid");
}

// crc of what each side holds now
static uint32_t crc_of(const gov_identity_io_t* io, bool copy) {
    char v[VALUE_MAX];
    uint32_t crc = 0;
    for (const Field& f : FIELDS) {
        if (copy) copy_value(io, f.key, v);
        else      main_value(io, f, v);
        crc = crc_add(crc, v);
    }
    return crc;
}

static bool copy_valid(const gov_identity_io_t* io, uint32_t* crc_out) {
    char v[VALUE_MAX], expected[12];
    copy_value(io, "valid", v);
    if (strcmp(v, "1") != 0) return false;
    *crc_out = crc_of(io, true);
    snprintf(expected, sizeof(expected), "%08lx", (unsigned long)*crc_out);
    copy_value(io, "crc", v);
    return strcmp(v, expected) == 0;
}

static bool restore(const gov_identity_io_t* io) {
    char v[VALUE_MAX];
    for (const Field& f : FIELDS) {
        copy_value(io, f.key, v);
        if (!io->main_set(f.ns, f.key, v)) return false;
    }
    return true;
}

gov_identity_result_t gov_identity_open(const gov_identity_io_t* io) {
    uint32_t crc;
    bool opened = io->open_main();
    if (opened && main_has(io, "prov_token")) {
        // new install package: the identity in the copy belongs to the past
        if (io->open_copy(true)) {
            char v[VALUE_MAX];
            copy_value(io, "valid", v);
            if (v[0] == '1') io->copy_set("valid", "0");
        }
        return GOV_IDENTITY_MAIN;
    }
    if (opened && main_complete(io)) return GOV_IDENTITY_MAIN;

    bool usable = io->open_copy(false) && copy_valid(io, &crc);
    if (!opened) {
        if (!usable || !io->reset_main()) return GOV_IDENTITY_UNREADABLE;
    } else {
        char here[VALUE_MAX], there[VALUE_MAX];
        main_value(io, {"crypto_store", "device_id"}, here);
        copy_value(io, "device_id", there);
        // another identity in the main store is never completed with this one
        if (!usable || (here[0] != '\0' && strcmp(here, there) != 0)) return GOV_IDENTITY_MISSING;
    }
    return restore(io) ? GOV_IDENTITY_RESTORED : GOV_IDENTITY_UNREADABLE;
}

bool gov_identity_sync(const gov_identity_io_t* io) {
    if (!main_complete(io) || main_has(io, "prov_token") || !io->open_copy(true)) return false;

    uint32_t mine = crc_of(io, false), theirs = 0;
    if (copy_valid(io, &theirs) && theirs == mine) return true;

    if (!io->copy_set("valid", "0")) return false;
    char v[VALUE_MAX];
    for (const Field& f : FIELDS) {
        main_value(io, f, v);
        if (!io->copy_set(f.key, v)) return false;
    }
    snprintf(v, sizeof(v), "%08lx", (unsigned long)mine);
    return io->copy_set("crc", v) && io->copy_set("valid", "1");
}

bool gov_platform_load(bool (*get)(const char*, const char*, char*, size_t), bool candidate, gov_platform_t* out) {
    static const char* KEYS[2][3] = { {"plat_mqtt", "plat_kc", "plat_realm"}, {"plat2_mqtt", "plat2_kc", "plat2_realm"} };
    const char* const* k = KEYS[candidate ? 1 : 0];
    return get("crypto_store", k[0], out->mqtt_uri, sizeof(out->mqtt_uri)) && out->mqtt_uri[0] &&
           get("crypto_store", k[1], out->keycloak_url, sizeof(out->keycloak_url)) && out->keycloak_url[0] &&
           get("crypto_store", k[2], out->realm, sizeof(out->realm)) && out->realm[0];
}
