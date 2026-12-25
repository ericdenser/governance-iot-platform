#include "AppState.h"
#include "gov_rt.h"

static const char* TAG            = "AppState";
static const char* NVS_ERR_NS     = "error_store";
static const char* NVS_MASK_KEY   = "active_mask";
static const char* NVS_MASK_HI    = "active_mask_hi";   // codes 32..63

// ---- Variáveis estáticas ----

DeviceState           AppState::_current          = DeviceState::NVS_INIT;
DeviceState           AppState::_previous         = DeviceState::NVS_INIT;
std::atomic<bool>     AppState::_ready{false};
static gov::Mutex     s_mutex;
static gov::Mutex     s_store_mutex;   // one mask write at a time, always with the latest value
AppState::StateListener AppState::_listener       = nullptr;
std::deque<AppError>  AppState::_errorQueue;
uint64_t              AppState::_activeErrorMask  = 0;

// ---- Helpers de arquivo ----

static uint64_t error_bit(ErrorCode code) {
    uint32_t idx = static_cast<uint32_t>(code);
    if (idx == 0 || idx >= 64) return 0; // NONE ou fora do range
    return (1ull << idx);
}

// Reads the mask only once it has the turn to write: an older one never lands after a newer one
static void nvs_save_mask(const uint64_t& active) {
    gov::Lock store(s_store_mutex);
    s_mutex.lock();
    uint64_t mask = active;
    s_mutex.unlock();
    gov::kv::set_int(NVS_ERR_NS, NVS_MASK_KEY, (int32_t)(uint32_t)mask);
    gov::kv::set_int(NVS_ERR_NS, NVS_MASK_HI, (int32_t)(uint32_t)(mask >> 32));
}

// ---- Inicialização ----

void AppState::init() {
    _ready = true;
    GLOGI(TAG, "AppState inicializado. Estado inicial: %s", toString(_current));
}

void AppState::loadPersistedErrors() {
    int32_t lo = 0, hi = 0;
    bool hasLo = gov::port().kv_get_int(NVS_ERR_NS, NVS_MASK_KEY, &lo);
    bool hasHi = gov::port().kv_get_int(NVS_ERR_NS, NVS_MASK_HI, &hi);
    if (!hasLo && !hasHi) return;
    uint64_t mask = ((uint64_t)(uint32_t)hi << 32) | (uint32_t)lo;
    s_mutex.lock();
    _activeErrorMask = mask;
    s_mutex.unlock();
    GLOGI(TAG, "activeErrorMask restaurado do NVS: 0x%016llX", (unsigned long long)mask);
}

void AppState::setListener(StateListener listener) {
    _listener = listener;
}

// ---- Transição de estado ----

void AppState::transition(DeviceState next, const Source& source) {
    if (!_ready) return;

    s_mutex.lock();
    DeviceState before = _current;
    _previous = before;
    _current  = next;
    s_mutex.unlock();

    GLOGI(TAG, "[%s::%s] %s --> %s",
             source.className.c_str(),
             source.method.c_str(),
             toString(before),
             toString(next));

    if (_listener) _listener(toString(next), nullptr, false);
}

// ---- Registro de erro ----

void AppState::setError(ErrorCode code, const std::string& msg, const Source& source,
                        const std::map<std::string, std::string>& details) {
    if (!_ready) return;

    AppError evt;
    evt.code     = code;
    evt.msg      = msg;
    evt.source   = source;
    evt.details  = details;
    evt.resolved = false;

    size_t   droppedCount = 0;
    bool     duplicate    = false;
    s_mutex.lock();
    // Erro igual ainda na fila nao entra de novo
    for (auto it = _errorQueue.rbegin(); it != _errorQueue.rend(); ++it) {
        if (it->code == code) {
            duplicate = !it->resolved && it->msg == msg;
            break;
        }
    }
    if (!duplicate) {
        constexpr size_t MAX_ERROR_QUEUE = 32;
        while (_errorQueue.size() >= MAX_ERROR_QUEUE) {
            _errorQueue.pop_front();  // descarta o mais antigo
            droppedCount++;
        }
        _errorQueue.push_back(evt);
    }
    uint64_t bit = error_bit(code);
    if (bit) _activeErrorMask |= bit;
    _previous = _current;
    _current  = DeviceState::ERROR;
    s_mutex.unlock();

    // Log fora do mutex pra nao bloquear outras tasks
    if (droppedCount > 0) {
        GLOGW(TAG, "Error queue overflow: dropped %u oldest entries", (unsigned)droppedCount);
    }

    nvs_save_mask(_activeErrorMask); // fora do mutex para não bloquear a task

    if (duplicate) {
        GLOGD(TAG, "[%s::%s] ERRO (%s) repetido, ja na fila", source.className.c_str(), source.method.c_str(), toString(code));
    } else {
        GLOGE(TAG, "[%s::%s] ERRO (%s): %s",
                 source.className.c_str(), source.method.c_str(),
                 toString(code), msg.c_str());
    }

    if (_listener) _listener(toString(code), msg.c_str(), true);
}

// ---- Resolução de erro ----

void AppState::resolveError(ErrorCode code) {
    uint64_t bit = error_bit(code);
    if (!bit) return;

    bool wasActive;

    s_mutex.lock();
    wasActive = (_activeErrorMask & bit) != 0;
    if (wasActive) {
        AppError evt;
        evt.code     = code;
        evt.resolved = true;
        _errorQueue.push_back(evt);
        _activeErrorMask &= ~bit;
    }
    s_mutex.unlock();

    if (wasActive) {
        nvs_save_mask(_activeErrorMask);
        GLOGI(TAG, "Erro [%s] marcado como resolvido — evento enfileirado.", toString(code));
    }
}

// ---- Consultas ----

bool AppState::isErrorActive(ErrorCode code) {
    uint64_t bit = error_bit(code);
    if (!bit) return false;
    s_mutex.lock();
    bool active = (_activeErrorMask & bit) != 0;
    s_mutex.unlock();
    return active;
}

bool AppState::hasActiveErrors() {
    s_mutex.lock();
    bool any = (_activeErrorMask != 0);
    s_mutex.unlock();
    return any;
}

bool AppState::hasQueuedErrors() {
    s_mutex.lock();
    bool has = !_errorQueue.empty();
    s_mutex.unlock();
    return has;
}

AppError AppState::popError() {
    s_mutex.lock();
    AppError e = _errorQueue.empty() ? AppError{} : _errorQueue.front();
    if (!_errorQueue.empty()) _errorQueue.pop_front();
    s_mutex.unlock();
    return e;
}

AppError AppState::peekError() {
    s_mutex.lock();
    AppError e = _errorQueue.empty() ? AppError{} : _errorQueue.front();
    s_mutex.unlock();
    return e;
}

// ---- Leitores de estado ----

DeviceState AppState::get() {
    if (!_ready) return _current;
    s_mutex.lock();
    DeviceState s = _current;
    s_mutex.unlock();
    return s;
}

DeviceState AppState::previous() {
    if (!_ready) return _previous;
    s_mutex.lock();
    DeviceState s = _previous;
    s_mutex.unlock();
    return s;
}

bool AppState::is(DeviceState state) {
    return get() == state;
}

// ---- toString ----

const char* AppState::toString(DeviceState state) {
    switch (state) {
        case DeviceState::NVS_INIT:             return "NVS_INIT";
        case DeviceState::WIFI_AP_MODE:         return "WIFI_AP_MODE";
        case DeviceState::WIFI_CONNECTING:      return "WIFI_CONNECTING";
        case DeviceState::TIME_SYNC:            return "TIME_SYNC";
        case DeviceState::PROVISIONING:         return "PROVISIONING";
        case DeviceState::PROVISIONING_SUCCESS: return "PROVISIONING_SUCCESS";
        case DeviceState::MQTT_WAITING_CONNECT: return "MQTT_WAITING_CONNECT";
        case DeviceState::MQTT_INIT:            return "MQTT_INIT";
        case DeviceState::OPERATIONAL:          return "OPERATIONAL";
        case DeviceState::OTA_FOUND:            return "OTA_FOUND";
        case DeviceState::OTA_SUCCESSFUL:       return "OTA_SUCCESSFUL";
        case DeviceState::BOOT_AUDIT:           return "BOOT_AUDIT";
        case DeviceState::FIRMWARE_ROLLBACK:    return "FIRMWARE_ROLLBACK";
        case DeviceState::OTA_DOWNLOADING:      return "OTA_DOWNLOADING";
        case DeviceState::REBOOTING:            return "REBOOTING";
        case DeviceState::ERROR:                return "ERROR";
        case DeviceState::HTTP_INIT:            return "HTTP_INIT";
        case DeviceState::HTTP_REQUEST:         return "HTTP_REQUEST";
        case DeviceState::WAITING_RESPONSE:     return "WAITING_RESPONSE";
        case DeviceState::COMMAND_COMPLETE:     return "COMMAND_COMPLETE";
        case DeviceState::SENSORS_INIT:         return "SENSORS_INIT";
        case DeviceState::CRITICAL_BATTERY:     return "CRITICAL_BATTERY";
        default:                                return "UNKNOWN";
    }
}

const char* AppState::toString(ErrorCode code) {
    switch (code) {
        case ErrorCode::NONE:                          return "NONE";
        case ErrorCode::NVS_INIT_FAIL:                 return "NVS_INIT_FAIL";
        case ErrorCode::NVS_WRITE_FAIL:                return "NVS_WRITE_FAIL";
        case ErrorCode::NVS_COMMIT_FAIL:               return "NVS_COMMIT_FAIL";
        case ErrorCode::NVS_LOAD_FAIL:                 return "NVS_LOAD_FAIL";
        case ErrorCode::WIFI_TIMEOUT:                  return "WIFI_TIMEOUT";
        case ErrorCode::TIME_SYNC_FAIL:                return "TIME_SYNC_FAIL";
        case ErrorCode::PROVISIONING_REQUEST_FAIL:     return "PROVISIONING_REQUEST_FAIL";
        case ErrorCode::PROVISIONING_RESPONSE_INVALID: return "PROVISIONING_RESPONSE_INVALID";
        case ErrorCode::MQTT_INIT_FAIL:                return "MQTT_INIT_FAIL";
        case ErrorCode::MQTT_DISCONNECTED:             return "MQTT_DISCONNECTED";
        case ErrorCode::OTA_FAIL:                      return "OTA_FAIL";
        case ErrorCode::HTTP_INIT_FAIL:                return "HTTP_INIT_FAIL";
        case ErrorCode::HTTP_REQUEST_FAIL:             return "HTTP_REQUEST_FAIL";
        case ErrorCode::MEMORY_ALOCATION_FAIL:         return "MEMORY_ALOCATION_FAIL";
        case ErrorCode::KEY_GENERATION_FAIL:           return "KEY_GENERATION_FAIL";
        case ErrorCode::CSR_SUBJECT_NAME_FAIL:         return "CSR_SUBJECT_NAME_FAIL";
        case ErrorCode::CSR_TO_PEM_FAIL:               return "CSR_TO_PEM_FAIL";
        case ErrorCode::KEY_MISSING:                   return "KEY_MISSING";
        case ErrorCode::CERT_MISSING:                  return "CERT_MISSING";
        case ErrorCode::TOPIC_SUBSCRIBE_FAIL:          return "TOPIC_SUBSCRIBE_FAIL";
        case ErrorCode::WATCHDOG_INIT_FAIL:            return "WATCHDOG_INIT_FAIL";
        case ErrorCode::WATCHDOG_ADD_FAIL:             return "WATCHDOG_ADD_FAIL";
        case ErrorCode::WATCHDOG_REMOVE_FAIL:          return "WATCHDOG_REMOVE_FAIL";
        case ErrorCode::TOPIC_FORMAT_INVALID:          return "TOPIC_FORMAT_INVALID";
        case ErrorCode::COMMAND_RESPONSE_INVALID:      return "COMMAND_RESPONSE_INVALID";
        case ErrorCode::DEVICE_ID_MISSING:             return "DEVICE_ID_MISSING";
        case ErrorCode::WIFI_CREDENTIALS_MISSING:      return "WIFI_CREDENTIALS_MISSING";
        case ErrorCode::FIRMWARE_VERSION_MISSING:      return "FIRMWARE_VERSION_MISSING";
        case ErrorCode::FIRMWARE_ROLLBACK_FAILED:      return "FIRMWARE_ROLLBACK_FAILED";
        case ErrorCode::WIFI_SWITCH_FAILED:            return "WIFI_SWITCH_FAILED";
        case ErrorCode::WIFI_ON_BACKUP:                return "WIFI_ON_BACKUP";
        case ErrorCode::PLATFORM_SET_FAILED:           return "PLATFORM_SET_FAILED";
        case ErrorCode::IDENTITY_RESTORED:             return "IDENTITY_RESTORED";
        case ErrorCode::UNKNOWN:                       return "UNKNOWN";
        default:                                       return "UNKNOWN";
    }
}
