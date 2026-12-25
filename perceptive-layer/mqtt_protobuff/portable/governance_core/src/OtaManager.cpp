#include "OtaManager.h"
#include "AppState.h"
#include "gov_rt.h"

static const char *TAG = "OtaManager";
static const char *OTA_NS  = "ota_store";
static const char *MAIN_NS = "main_store";

// Falha ja reportada pelo ota_task_routine: tira o alvo pra o boot audit nao reportar de novo
static void clear_ota_target() {
    gov::kv::erase(OTA_NS, "target_ver");
    gov::kv::erase(OTA_NS, "target_sha");
}

static std::string running_version() { return gov::kv::get_str(MAIN_NS, "fw_version"); }
static std::string running_sha()     { return gov::kv::get_str(MAIN_NS, "fw_sha"); }

bool OtaManager::available() { return gov::port().ota != nullptr; }

bool OtaManager::verify_and_update(const std::string& newVersion, std::string &url_bin, std::string &newVersionSHA, std::string &msgOut, void (*onProgress)(void), bool force) {

    if (!available()) {
        msgOut = "Hardware sem suporte a atualizacao de firmware";
        GLOGE(TAG, "%s", msgOut.c_str());
        return false;
    }

    std::string current_version_sha = running_sha();

    if (current_version_sha == newVersionSHA) {
        GLOGE(TAG, "Stopping OTA download due same firmware SHA256.");
        msgOut = "Stopping OTA download due same firmware SHA256";
        return false;
    }

    std::string invalid_sha = gov::kv::get_str(OTA_NS, "invalid_sha");
    bool invalid_sha_exists = !invalid_sha.empty();

    GLOGI(TAG, "Versao nova: %s (SHA %s) | SHA atual: %s | SHA banido: %s",
             newVersion.c_str(), newVersionSHA.c_str(),
             current_version_sha.c_str(),
             invalid_sha.c_str());

    if (invalid_sha_exists && newVersionSHA == invalid_sha && force) {
        GLOGW(TAG, "SHA banido localmente, mas a plataforma reativou a versao. Liberando.");
        gov::kv::erase(OTA_NS, "invalid_sha");
        gov::kv::erase(OTA_NS, "invalid_ver");
    } else if (invalid_sha_exists && newVersionSHA == invalid_sha) {
        msgOut = "Firmware v" + newVersion + " marcado como invalido (SHA banido). Update abortado.";
        GLOGI(TAG, "%s", msgOut.c_str());
        return false;
    }

    if (newVersion.empty() || newVersionSHA.empty()) {
        msgOut = "Firmware enviado nao possui versao ou nao possui sha reportado.";
        GLOGE(TAG, "%s", msgOut.c_str());
        return false;
    }

    msgOut = "Atualizacao encontrada! Baixando v" + newVersion;
    gov::kv::set_str(OTA_NS, "target_ver", newVersion.c_str());
    gov::kv::set_str(OTA_NS, "target_sha", newVersionSHA.c_str());
    GLOGI(TAG, "%s", msgOut.c_str());

    return download_OTA(url_bin, newVersion, newVersionSHA, msgOut, onProgress);
}

void OtaManager::set_valid_version() {
    if (!available()) return;
    const gov_ota_port_t* ota = gov::port().ota;

    if (!ota->pending_verify || !ota->pending_verify()) {
        GLOGW(TAG, "Firmware ja estava validado ou nao requer validacao.");
        return;
    }

    GLOGI(TAG, "Primeiro boot apos OTA. Validando firmware...");
    if (ota->mark_valid && ota->mark_valid()) {
        GLOGI(TAG, "Firmware marcado como VALIDO. Rollback cancelado.");
        clear_ota_target();
        gov::kv::set_int(OTA_NS, "ota_notified", 0);
    } else {
        GLOGE(TAG, "Falha ao marcar firmware como valido!");
    }
}

void OtaManager::set_invalid_version(std::string& reason) {
    const gov_ota_port_t* ota = gov::port().ota;
    // Sem app valida no outro slot, invalidar so baniria o firmware que esta rodando
    if (ota == nullptr || !ota->can_rollback || !ota->mark_invalid_and_restart || !ota->can_rollback()) {
        GLOGE(TAG, "Rollback impossivel (reason: %s): sem app valida no outro slot. Mantendo firmware atual.",
                 reason.c_str());
        return;
    }

    std::string current_version     = running_version();
    std::string current_version_sha = running_sha();
    GLOGE(TAG, "ROLLBACK ATIVADO, REASON: [%s].", reason.c_str());

    // invalid_ver = payload pro backend; invalid_sha = validacao interna.
    gov::kv::set_str(OTA_NS, "invalid_ver",    current_version.c_str());
    gov::kv::set_str(OTA_NS, "invalid_sha",    current_version_sha.c_str());
    gov::kv::set_str(OTA_NS, "rollbackReason", reason.c_str());
    gov::kv::set_str(OTA_NS, "target_ver",     current_version.c_str());
    gov::kv::set_str(OTA_NS, "target_sha",     current_version_sha.c_str());

    GLOGW(TAG, "Firmware v%s (SHA %s) banido no NVS. Iniciando rollback...",
             current_version.c_str(), current_version_sha.c_str());
    ota->mark_invalid_and_restart();
}

bool OtaManager::verify_rollback(std::string& msgOut, std::string& outInvalidVer) {
    outInvalidVer.clear();

    const gov_ota_port_t* ota = gov::port().ota;
    char slot[24] = "";
    if (ota == nullptr || !ota->last_invalid_slot || !ota->last_invalid_slot(slot, sizeof(slot))) {
        return false;
    }

    std::string target_ver = gov::kv::get_str(OTA_NS, "target_ver");
    std::string target_sha = gov::kv::get_str(OTA_NS, "target_sha");

    if (target_sha.empty()) {
        if (!gov::kv::get_str(OTA_NS, "invalid_sha").empty()) {
            GLOGI(TAG, "Rollback ja foi processado neste boot");
            return false;
        }
        msgOut = "Rollback na particao '" + std::string(slot) + "' — firmware alvo desconhecido";
        GLOGW(TAG, "%s", msgOut.c_str());
        return true;
    }

    GLOGE(TAG, "ROLLBACK: particao='%s' versao_falhou=v%s SHA=%s",
             slot, target_ver.c_str(), target_sha.c_str());

    gov::kv::set_str(OTA_NS, "invalid_ver", target_ver.c_str());
    gov::kv::set_str(OTA_NS, "invalid_sha", target_sha.c_str());
    clear_ota_target();

    std::string prev_ver = gov::kv::get_str(OTA_NS, "prev_ver");
    std::string prev_sha = gov::kv::get_str(OTA_NS, "prev_sha");
    if (!prev_ver.empty() || !prev_sha.empty()) {
        if (!prev_ver.empty()) gov::kv::set_str(MAIN_NS, "fw_version", prev_ver.c_str());
        if (!prev_sha.empty()) gov::kv::set_str(MAIN_NS, "fw_sha",     prev_sha.c_str());
        GLOGI(TAG, "main_store restaurado apos rollback (v%s SHA %s).",
                 prev_ver.empty() ? "?" : prev_ver.c_str(),
                 prev_sha.empty() ? "?" : prev_sha.c_str());
    }

    // outInvalidVer vai no payload (contrato backend: params.invalid_ver = versao).
    outInvalidVer = target_ver;
    msgOut = "Firmware v" + target_ver +
             " causou rollback na particao '" + slot + "'. Banido.";
    return true;
}

bool OtaManager::select_previous(std::string& msgOut) {
    const gov_ota_port_t* ota = gov::port().ota;
    if (ota == nullptr || !ota->select_previous) {
        msgOut = "Hardware sem suporte a rollback de firmware";
        return false;
    }
    char err[96] = "";
    if (!ota->select_previous(err, sizeof(err))) {
        msgOut = std::string("Falha ao setar partição: ") + err;
        return false;
    }
    return true;
}

static void on_download_begin() {
    AppState::transition(DeviceState::OTA_DOWNLOADING, {TAG, "download_OTA"});
}

bool OtaManager::download_OTA(std::string &urlBin, const std::string& newVersion, const std::string& newVersionSHA, std::string &msgOut, void (*onProgress)(void)) {

    gov_ota_progress_t progress = {};
    progress.on_begin    = on_download_begin;
    progress.on_progress = onProgress;

    char err[160] = "";
    if (!gov::port().ota->download(urlBin.c_str(), &progress, err, sizeof(err))) {
        msgOut = err[0] ? err : "OTA upgrade failed";
        GLOGE(TAG, "%s", msgOut.c_str());
        clear_ota_target();
        return false;
    }

    // So agora a imagem atual vira a anterior (alvo do rollback)
    gov::kv::set_str(OTA_NS, "prev_ver", running_version().c_str());
    gov::kv::set_str(OTA_NS, "prev_sha", running_sha().c_str());
    gov::kv::set_int(OTA_NS, "crash_count", 0);

    gov::kv::set_str(MAIN_NS, "fw_version", newVersion.c_str());
    gov::kv::set_str(MAIN_NS, "fw_sha", newVersionSHA.c_str());
    GLOGI(TAG, "Versao %s e SHA %s salvos em main_store/fw_version e fw_sha.", newVersion.c_str(), newVersionSHA.c_str());

    msgOut = "Upgrade successful. Rebooting...";
    GLOGI(TAG, "%s", msgOut.c_str());
    gov::sleep_ms(1000);
    gov::port().restart();
    return true;
}
