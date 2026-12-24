#include "CommandProcessor.h"
#include <string>
#include "cJSON.h"
#include <cstring>
#include "AppState.h"
#include <unordered_map>
#include <algorithm>
#include <cctype>
#include <atomic>
#include <initializer_list>
#include "OtaManager.h"
#include "WatchdogManager.h"
#include "gov_rt.h"

static const char* TAG = "CommandProcessor";

struct OtaTaskParams {
    std::string newVersion;
    std::string url_bin;
    std::string newVersionSHA;
    bool        force = false;   // platform reactivated a version this device may have banned
};

struct RebootParams { uint32_t delay_ms; };
struct DeepSleepParams { uint64_t duration_s; };

// get string -> enum
static CommandType getCommandType(std::string cmd) {

    std::transform(cmd.begin(), cmd.end(), cmd.begin(),
        [](unsigned char c){ return std::tolower(c); });

    static const std::unordered_map<std::string, CommandType> commandMap = {
        {"update",             CommandType::UPDATE},
        {"deep_sleep",         CommandType::DEEP_SLEEP},
        {"reboot",             CommandType::REBOOT},
        {"firmware_rollback",  CommandType::FIRMWARE_ROLLBACK},
        {"wifi_set",           CommandType::WIFI_SET},
        {"wifi_switch",        CommandType::WIFI_SWITCH},
        {"platform_set",       CommandType::PLATFORM_SET}
    };

    auto it = commandMap.find(cmd);

    if (it != commandMap.end()) {
        return it->second;
    }

    return CommandType::UNKNOWN;
}


// One update at a time; the device state is no guard (an error or a reconnect changes it mid-download)
static std::atomic<bool> s_ota_running{false};

static void ota_task_routine(void* pvParameters) {

    OtaTaskParams* params = (OtaTaskParams*)pvParameters;

    std::string msgOut;
    WatchdogManager::addToCurrentTask();

    // cleared once the result is reported
    gov::kv::set_str("ota_store", "running_ver", params->newVersion.c_str());

    bool success = OtaManager::verify_and_update(
        params->newVersion,
        params->url_bin,
        params->newVersionSHA,
        msgOut,
        WatchdogManager::reset,
        params->force
    );

    WatchdogManager::removeFromCurrentTask();

    if (!success) {
        AppState::setError(
            ErrorCode::OTA_FAIL,
            msgOut,
            {TAG, "ota_task_routine"},
            {
                {"attempted_version", params->newVersion},
                {"attempted_sha",     params->newVersionSHA}
            }
        );
    }

    delete params;
    s_ota_running = false;
}

static void reboot_task(void* pv) {
    RebootParams* p = (RebootParams*)pv;
    uint32_t delay_ms = p->delay_ms;
    delete p;

    GLOGI(TAG, "Reboot in %u ms", (unsigned)delay_ms);
    gov::sleep_ms(delay_ms);
    gov::port().restart();
}

static void deep_sleep_task(void* pv) {
    DeepSleepParams* p = (DeepSleepParams*)pv;
    uint64_t duration_s = p->duration_s;
    delete p;
    GLOGI(TAG, "Deep sleep for %llu s", (unsigned long long)duration_s);
    gov::sleep_ms(1000);
    gov::port().deep_sleep(duration_s);
}

// The hardware cannot run this command: reported once, nothing else happens
static void refuse_unsupported(const std::string& command) {
    std::string msg = "Comando " + command + " nao suportado por este hardware";
    GLOGW(TAG, "%s", msg.c_str());
    AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, msg, {TAG, "manage"}, {{"command", command}});
}

// This firmware has no such command: reported, so the platform does not wait for the timeout
static void refuse_unknown(const std::string& command) {
    std::string msg = "Comando " + command + " desconhecido por este firmware";
    GLOGW(TAG, "%s", msg.c_str());
    AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, msg, {TAG, "manage"}, {{"command", command}});
}

static std::atomic<bool> s_completed_now{false};

bool CommandProcessor::takeCompletedNow() { return s_completed_now.exchange(false); }

// SSID 1-32 bytes; password empty (open network) or a WPA passphrase of 8-63 chars
static bool valid_wifi(const cJSON* ssid, const cJSON* pass, std::string& why) {
    if (!cJSON_IsString(ssid) || !cJSON_IsString(pass)) { why = "ssid e password precisam ser texto"; return false; }
    size_t s = strlen(ssid->valuestring), p = strlen(pass->valuestring);
    if (s < 1 || s > 32) { why = "ssid precisa ter de 1 a 32 bytes"; return false; }
    if (p != 0 && (p < 8 || p > 63)) { why = "password precisa ser vazia ou ter de 8 a 63 caracteres"; return false; }
    return true;
}

static void refuse(const std::string& command, const std::string& why) {
    GLOGE(TAG, "%s recusado: %s", command.c_str(), why.c_str());
    AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, command + " recusado: " + why, {TAG, "manage"},
                       {{"command", command}});
}

// scheme://host..., at most 200 printable chars without quotes
static bool valid_url(const cJSON* node, std::initializer_list<const char*> schemes, std::string& out) {
    if (!cJSON_IsString(node)) return false;
    out = node->valuestring;
    while (!out.empty() && out.back() == '/') out.pop_back();
    if (out.size() >= GOV_PLATFORM_VALUE_MAX) return false;
    for (unsigned char c : out) if (c <= ' ' || c >= 0x7f || c == '"' || c == '\\') return false;
    for (const char* s : schemes) {
        if (out.rfind(s, 0) == 0 && out.size() > strlen(s) && out[strlen(s)] != ':') return true;
    }
    return false;
}

static bool valid_realm(const cJSON* node) {
    if (!cJSON_IsString(node)) return false;
    size_t n = strlen(node->valuestring);
    if (n < 1 || n > 64) return false;
    for (const char* p = node->valuestring; *p; p++) if (!isalnum((unsigned char)*p) && !strchr("-_.", *p)) return false;
    return true;
}

// A restart that changes network or platform is already on its way
static bool change_pending() {
    return gov::kv::get_int("crypto_store", "wifi_switch", 0) != 0 ||
           gov::kv::get_int("crypto_store", "plat_switch", GOV_PLATFORM_IDLE) != GOV_PLATFORM_IDLE;
}

// A restart now would roll it back
static bool image_unconfirmed() {
    const gov_ota_port_t* ota = gov::port().ota;
    return ota != nullptr && ota->pending_verify != nullptr && ota->pending_verify();
}

static void remember_command(const std::string& command) {
    gov::kv::set_str("command_store", "lastCommand", command.c_str());
    gov::kv::set_int("command_store", "commandNotified", 0);   // notified on the next boot
}


// Func principal responsável por desserializar payload e tratar comando
bool CommandProcessor::manage(const std::string& payload) {
    
    // Extrair o subtópico (commands/macaddress/ota -> ota)
    // size_t lastSlashPos = topic.rfind('/');
    // if (lastSlashPos == std::string::npos) {
    //     GLOGE(TAG, "Topic format invalid: %s", topic.c_str());
    //     return false;
    // }
    
    // Pega a substring logo após a última '/'
    // std::string subtopic = topic.substr(lastSlashPos + 1); 
    // GLOGI(TAG, "Processing command: [%s]", subtopic.c_str());

    // Parse do JSON
    GLOGI(TAG, "Command received (%u bytes)", (unsigned)payload.size());

    cJSON* root = cJSON_Parse(payload.c_str());
    if (root == NULL) {
        GLOGE(TAG, "The payload (%u bytes) is not a valid JSON.", (unsigned)payload.size());
        std::string msgOut = "The payload (" + std::to_string(payload.size()) + " bytes) is not a valid JSON.";
        AppState::setError(
            ErrorCode::COMMAND_RESPONSE_INVALID, 
            msgOut, 
            {TAG, "manage"}
        );
        return false;
    }  

    cJSON* command = cJSON_GetObjectItem(root, "command");
    if (!cJSON_IsString(command)) {
        GLOGE(TAG, "Command is not string value");
        std::string msgOut = "Cannot read command (not String)";
        AppState::setError(
            ErrorCode::PROVISIONING_RESPONSE_INVALID,
            msgOut,
            {TAG, "manage"}
        );
        cJSON_Delete(root);
        return false;
    }

    std::string finalCommand = command->valuestring;

    cJSON* payloadJson = cJSON_GetObjectItem(root, "payload");
    if (!cJSON_IsObject(payloadJson)) {
        GLOGE(TAG, "Payload is not string value");
        std::string msgOut = "Payload is missing or is not an object.";
        AppState::setError(
            ErrorCode::PROVISIONING_RESPONSE_INVALID,
            msgOut,
            {TAG, "manage"}
        );
        cJSON_Delete(root);
        return false;
    }

    bool success = false;


    // TREAT COMMAND
    switch (getCommandType(finalCommand)) {
        
        // =========== OTA COMMAND ==========
        case CommandType::UPDATE: {

            cJSON* newVersion = cJSON_GetObjectItem(payloadJson, "version");
            cJSON* url = cJSON_GetObjectItem(payloadJson, "url");
            cJSON* newVersionSHA = cJSON_GetObjectItem(payloadJson, "versionSHA");

            if (newVersion == NULL) {
                GLOGE(TAG, "Key 'version' not found in payload.");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Missing 'version'", {TAG, "manage"});
                break;
            }
            if (url == NULL) {
                GLOGE(TAG, "Key 'url' not found in payload.");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Missing 'url'", {TAG, "manage"});
                break;
            }
            if (newVersionSHA == NULL) {
                GLOGE(TAG, "Key 'versionSHA' not found in payload.");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Missing 'versionSHA'", {TAG, "manage"});
                break;
            }

            if (!cJSON_IsString(newVersion)) {
                GLOGE(TAG, "'version' is not a string.");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Version is not a string", {TAG, "manage"});
                break;
            }
            if (!cJSON_IsString(url)) {
                GLOGE(TAG, "'url' is not a string.");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Url is not a string", {TAG, "manage"});
                break;
            }
            if (!cJSON_IsString(newVersionSHA)) {
                GLOGE(TAG, "'versionSHA' is not a string.");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "versionSHA is not a string", {TAG, "manage"});
                break;
            }

            if (newVersion->valuestring[0] == '\0' || newVersionSHA->valuestring[0] == '\0') {
                GLOGE(TAG, "'version' or 'versionSHA' is empty.");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Empty 'version' or 'versionSHA'", {TAG, "manage"});
                break;
            }

            if (!OtaManager::available()) {
                refuse_unsupported(finalCommand);
                break;
            }

            if (s_ota_running.exchange(true)) {
                GLOGW(TAG, "OTA already in progress, ignoring duplicate command.");
                success = true;
                break;
            }

            GLOGI(TAG, "OTA COMMAND RECEIVED FOR UPGRADING TO v%s", newVersion->valuestring);
            AppState::transition(DeviceState::OTA_FOUND, {TAG, "manage"});

            OtaTaskParams* params = new OtaTaskParams();
            params->newVersion = newVersion->valuestring;
            params->url_bin = url->valuestring;
            params->newVersionSHA = newVersionSHA->valuestring;
            params->force = cJSON_IsTrue(cJSON_GetObjectItem(payloadJson, "force"));

            if (gov::start_thread("ota_update_task", 8192, 5, ota_task_routine, params)) {
                GLOGI(TAG, "Task de OTA criada com sucesso.");
                success = true;
            } else {
                GLOGE(TAG, "Falha ao criar Task de OTA. Memoria insuficiente?");
                AppState::setError(ErrorCode::OTA_FAIL, "Failed to create OTA Task", {TAG, "manage"});
                delete params;
                s_ota_running = false;
                success = false;
            }

            break; 
        }

        // ========  SLEEP COMMAND ===========
        case CommandType::DEEP_SLEEP: {
            if (gov::port().deep_sleep == nullptr) {
                refuse_unsupported(finalCommand);
                break;
            }

            cJSON* duration = cJSON_GetObjectItem(payloadJson, "duration_s");

            if (!cJSON_IsNumber(duration) || duration == NULL) {
                GLOGE(TAG, "Json content invalid. Duration is not a num or its NULL.");
                std::string msgOut = "Json content invalid. Duration is not a num or its NULL.";
                AppState::setError(
                    ErrorCode::COMMAND_RESPONSE_INVALID, 
                    msgOut, 
                    {TAG, "manage"}
                );
                break;
            }

            if (duration->valueint <= 0) {
                GLOGE(TAG, "Duracao invalida, tempo menor igual a 0");
                std::string msgOut = "Json content invalid. Duration is less or equal than 0.";
                AppState::setError(
                    ErrorCode::COMMAND_RESPONSE_INVALID, 
                    msgOut, 
                    {TAG, "manage"}
                );
                break;
            }

            GLOGI(TAG, "Sleeping command received: %d s", duration->valueint);

            remember_command(finalCommand);

            DeepSleepParams* p = new DeepSleepParams { (uint64_t) duration->valueint};
            if (!gov::start_thread("deep_sleep_delay", 3072, 5, deep_sleep_task, p)) {
                GLOGE(TAG, "FAILED creating deep_sleep_task");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Failed to create deep sleep task", {TAG, "manage"});
                delete p;
                break;
            }

            success = true;
            break;
        }

        // ========  REBOOT COMMAND ===========
        case CommandType::REBOOT: {
            GLOGI(TAG, "Comando REBOOT recebido.");

            remember_command(finalCommand);

            RebootParams* p = new RebootParams { 5000 };
            if (!gov::start_thread("reboot_delay", 3072, 5, reboot_task, p)) {
                GLOGE(TAG, "FAILED creating reboot_task");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Failed to create reboot task", {TAG, "manage"});
                delete p;
                break;
            }

            success = true;
            break;
        }

        
        case CommandType::FIRMWARE_ROLLBACK: {
            if (!OtaManager::available()) {
                refuse_unsupported(finalCommand);
                break;
            }

            std::string prev_ver   = gov::kv::get_str("ota_store", "prev_ver");
            std::string prev_sha   = gov::kv::get_str("ota_store", "prev_sha");
            std::string fw_version = gov::kv::get_str("main_store", "fw_version");
            std::string fw_sha     = gov::kv::get_str("main_store", "fw_sha");

            if (prev_sha.empty()) {
                GLOGE(TAG, "Nenhum SHA anterior registrado no NVS — rollback abortado.");
                AppState::setError(ErrorCode::FIRMWARE_ROLLBACK_FAILED,
                                   "Nenhum firmware anterior registrado", {TAG, "manage"});
                break;
            }

            if (prev_sha == fw_sha) {
                GLOGW(TAG, "Já no firmware anterior (v%s) — rollback ignorado.", fw_version.c_str());
                break;
            }

            // slot first: nothing is rewritten when the hardware refuses
            std::string slotErr;
            if (!OtaManager::select_previous(slotErr)) {
                GLOGE(TAG, "%s", slotErr.c_str());
                AppState::setError(ErrorCode::FIRMWARE_ROLLBACK_FAILED, slotErr, {TAG, "manage"});
                break;
            }

            gov::kv::set_str("main_store", "fw_version", prev_ver.c_str());
            gov::kv::set_str("main_store", "fw_sha",     prev_sha.c_str());
            gov::kv::erase("ota_store", "prev_ver");
            gov::kv::erase("ota_store", "prev_sha");
            remember_command(finalCommand);

            GLOGI(TAG, "Rollback forçado para v%s. Reiniciando...", prev_ver.c_str());
            gov::sleep_ms(500);
            RebootParams* p = new RebootParams{ 500 };
            gov::start_thread("reboot_delay", 3072, 5, reboot_task, p);
            success = true;
            break;

        }

        // ========  WIFI_SET: stores the backup network, no restart ===========
        case CommandType::WIFI_SET: {
            cJSON* ssid = cJSON_GetObjectItem(payloadJson, "ssid");
            cJSON* pass = cJSON_GetObjectItem(payloadJson, "password");
            std::string why;
            if (!valid_wifi(ssid, pass, why)) {
                refuse(finalCommand, why);
                break;
            }
            if (!gov::kv::set_str("crypto_store", "wifi2_ssid", ssid->valuestring) ||
                !gov::kv::set_str("crypto_store", "wifi2_pass", pass->valuestring)) {
                AppState::setError(ErrorCode::NVS_WRITE_FAIL, "Falha gravando a rede reserva", {TAG, "manage"});
                break;
            }
            GLOGI(TAG, "Rede reserva gravada: [%s]", ssid->valuestring);
            remember_command(finalCommand);
            s_completed_now = true;
            success = true;
            break;
        }

        // ========  WIFI_SWITCH: restart onto the backup network ===========
        case CommandType::WIFI_SWITCH: {
            if (gov::kv::get_str("crypto_store", "wifi2_ssid").empty()) {
                refuse(finalCommand, "nenhuma rede reserva gravada");
                break;
            }
            if (gov::kv::get_int("crypto_store", "plat_switch", GOV_PLATFORM_IDLE) != GOV_PLATFORM_IDLE) {
                refuse(finalCommand, "troca de plataforma em andamento");
                break;
            }
            // the next boot tries the backup; it only becomes the primary once MQTT connects on it
            gov::kv::set_int("crypto_store", "wifi_switch", 1);
            remember_command(finalCommand);

            RebootParams* p = new RebootParams { 5000 };
            if (!gov::start_thread("reboot_delay", 3072, 5, reboot_task, p)) {
                GLOGE(TAG, "FAILED creating reboot_task");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Failed to create reboot task", {TAG, "manage"});
                gov::kv::erase("crypto_store", "wifi_switch");
                delete p;
                break;
            }
            success = true;
            break;
        }

        // ========  PLATFORM_SET: restart to try another broker and Keycloak ===========
        case CommandType::PLATFORM_SET: {
            std::string mqtt, keycloak;
            cJSON* realm = cJSON_GetObjectItem(payloadJson, "realm");
            // nosemgrep: javascript.lang.security.detect-insecure-websocket.detect-insecure-websocket -- accepted prefixes, no connection
            if (!valid_url(cJSON_GetObjectItem(payloadJson, "mqtt_uri"), {"mqtt://", "mqtts://", "ws://", "wss://"}, mqtt) ||
                !valid_url(cJSON_GetObjectItem(payloadJson, "keycloak_url"), {"http://", "https://"}, keycloak) || !valid_realm(realm)) {
                refuse(finalCommand, "mqtt_uri, keycloak_url ou realm invalido");
                break;
            }
            if (s_ota_running || image_unconfirmed() || change_pending()) {
                refuse(finalCommand, "atualizacao ou troca de rede/plataforma em andamento");
                break;
            }
            // the stage goes last: without it the candidate is ignored
            if (!gov::kv::set_str("crypto_store", "plat2_mqtt", mqtt.c_str()) ||
                !gov::kv::set_str("crypto_store", "plat2_kc", keycloak.c_str()) ||
                !gov::kv::set_str("crypto_store", "plat2_realm", realm->valuestring) ||
                !gov::kv::set_int("crypto_store", "plat_switch", GOV_PLATFORM_REQUESTED)) {
                AppState::setError(ErrorCode::NVS_WRITE_FAIL, "Falha gravando a plataforma nova", {TAG, "manage"});
                break;
            }
            remember_command(finalCommand);

            RebootParams* p = new RebootParams { 5000 };
            if (!gov::start_thread("reboot_delay", 3072, 5, reboot_task, p)) {
                GLOGE(TAG, "FAILED creating reboot_task");
                AppState::setError(ErrorCode::COMMAND_RESPONSE_INVALID, "Failed to create reboot task", {TAG, "manage"});
                gov::kv::erase("crypto_store", "plat_switch");
                delete p;
                break;
            }
            success = true;
            break;
        }

        // ========  UNKNOWN COMMAND ===========
        case CommandType::UNKNOWN:
        default: {
            refuse_unknown(finalCommand);
            break;
        }
    }

    cJSON_Delete(root);
    return success;
}