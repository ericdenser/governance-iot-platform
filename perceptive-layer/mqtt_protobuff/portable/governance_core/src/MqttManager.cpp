#include "MqttManager.h"
#include "AuthManager.h"
#include "AppState.h"
#include "WatchdogManager.h"
#include "gov_rt.h"
#include <atomic>
#include <vector>
#include <utility>
#include <algorithm>
#include <functional>

#define MAX_RECONNECT_ATTEMPTS  5
#define RECONNECT_DELAY_MS      5000
#define RECONNECT_JITTER_MS     5000   // a fleet that lost the broker together does not come back in lockstep
// The JWT fetch is an HTTPS request (TLS handshake): it runs on this worker, never on the event callback
#define WORKER_STACK_SIZE       8192
#define WORKER_TICK_MS          200
// TLS needs a large contiguous block; below this, only a reboot defragments the heap
#define LOW_MEM_BLOCK_BYTES     (20 * 1024)
#define LOW_MEM_MAX_FAILS       3

static const char *TAG = "MqttManager";
// Shared by the main loop, the worker, the publishers and the client's event thread
static std::atomic<bool> s_started{false};
static MqttManager::MessageCallback s_message_callback = nullptr;

static std::string s_current_jwt;
static std::string s_device_id;

static std::atomic<int>     s_reconnect_count{0};
static std::atomic<bool>    s_worker_started{false};
// Deadlines read by the worker, 0 = not armed
static std::atomic<int64_t> s_reconnect_at_us{0};
static std::atomic<int64_t> s_refresh_at_us{0};
static std::atomic<int64_t> s_refresh_period_us{0};
static std::atomic<bool>    s_is_connected{false};
static std::atomic<bool>    s_error_reported{false};
static std::atomic<bool>    s_boot_audited{false};
static std::atomic<bool>    s_jwt_pending{false};
static std::atomic<bool>    s_connect_failed{false};
static std::atomic<bool>    s_audit_pending{false};
static std::atomic<bool>    s_planned_drop{false};   // the refresh dropped the connection itself
static std::atomic<int>     s_low_mem_fails{0};
static gov::Sem             s_ack_sem;
static std::atomic<int>     s_last_acked_id{-1};

static std::vector<std::pair<std::string, int>> s_subscriptions;
static gov::Mutex           s_subscriptions_mutex;   // never held while calling the client, which has its own lock

static gov_mqtt_config_t make_config() {
    gov_mqtt_config_t cfg = {};
    cfg.uri          = gov::config().mqtt_broker_uri;
    cfg.client_id    = s_device_id.c_str();
    cfg.username     = s_current_jwt.c_str();
    cfg.password     = "unused";
    cfg.keep_session = true;
    return cfg;
}

static void resubscribe_all() {
    std::vector<std::pair<std::string, int>> topics;
    {
        gov::Lock l(s_subscriptions_mutex);
        topics = s_subscriptions;
    }
    for (const auto& [topic, qos] : topics) {
        int msg_id = gov::port().mqtt_subscribe(topic.c_str(), qos);
        if (msg_id >= 0) {
            GLOGI(TAG, "Re-inscrito no tópico: %s (msg_id=%d)", topic.c_str(), msg_id);
        } else {
            GLOGE(TAG, "Falha ao re-inscrever no tópico: %s", topic.c_str());
        }
    }
}

static void schedule_reconnect();

static void do_refresh() {
    if (!s_started) return;
    // the connection stays up until a new token is in hand
    if (!AuthManager::renew()) {
        s_refresh_at_us = gov::now_us() + (int64_t)gov::config().jwt_retry_s * 1000000LL;
        GLOGW(TAG, "Refresh do JWT falhou: conexao mantida, nova tentativa em %us", (unsigned)gov::config().jwt_retry_s);
        return;
    }
    GLOGI(TAG, "JWT renovado: reconectando com o novo token.");
    // DISCONNECTED reconnects at once with the new JWT from the cache (no outage jitter)
    s_planned_drop = true;
    gov::port().mqtt_disconnect();
}

// Runs on the worker RECONNECT_DELAY_MS after a disconnect
static void do_reconnect() {
    if (!s_started) return;
    int attempt = ++s_reconnect_count;
    GLOGW(TAG, "[%d/%d] Tentando reconectar ao broker MQTT...", attempt, MAX_RECONNECT_ATTEMPTS);

    s_current_jwt = AuthManager::getJwt();
    if (s_current_jwt.empty()) {
        GLOGE(TAG, "JWT vazio no reconnect - nova tentativa agendada.");
        // only where the port can measure the heap
        if (gov::port().largest_free_block) {
            size_t largest = gov::port().largest_free_block();
            if (largest < LOW_MEM_BLOCK_BYTES && ++s_low_mem_fails >= LOW_MEM_MAX_FAILS) {
                GLOGE(TAG, "Sem memoria para TLS apos %d tentativas (maior bloco %u). Reiniciando.",
                      s_low_mem_fails.load(), (unsigned)largest);
                gov::port().restart();
            }
        }
        schedule_reconnect();
        return;
    }

    gov_mqtt_config_t cfg = make_config();
    gov::port().mqtt_reconnect(&cfg);
}

// Takes a deadline that has passed; one set again meanwhile by another thread stays
static bool take_due(std::atomic<int64_t>& at_us, int64_t now, int64_t next = 0) {
    int64_t at = at_us;
    return at != 0 && now >= at && at_us.compare_exchange_strong(at, next);
}

static void mqtt_worker_task(void*) {
    WatchdogManager::addToCurrentTask();
    for (;;) {
        WatchdogManager::reset();
        gov::sleep_ms(WORKER_TICK_MS);
        // no client yet: the token failed at init, asked again every jwt_retry_s
        if (s_jwt_pending && !s_started && AuthManager::retryAllowed()) {
            MqttManager::init_mqtt();
            continue;
        }
        int64_t now = gov::now_us();
        if (take_due(s_refresh_at_us, now, now + s_refresh_period_us)) do_refresh();
        if (take_due(s_reconnect_at_us, now)) do_reconnect();
    }
}

// Agenda próxima tentativa ou seta erro se esgotou as tentativas
static void schedule_reconnect() {
    if (s_reconnect_count >= MAX_RECONNECT_ATTEMPTS) {
        if (!s_error_reported.exchange(true)) {
            GLOGE(TAG, "Broker inacessível após %d tentativas. Setando erro.", MAX_RECONNECT_ATTEMPTS);
            AppState::setError(
                ErrorCode::MQTT_DISCONNECTED,
                "Broker MQTT inacessível após 5 tentativas de reconexão",
                {TAG, "schedule_reconnect"}
            );
        }
        return;
    }
    // device id spreads the fleet, the clock varies it between attempts
    uint64_t mix = (uint64_t)std::hash<std::string>{}(s_device_id) ^ (uint64_t)gov::now_us();
    int delay_ms = RECONNECT_DELAY_MS + (int)(mix % RECONNECT_JITTER_MS);
    s_reconnect_at_us = gov::now_us() + (int64_t)delay_ms * 1000;
    GLOGW(TAG, "Reconexão agendada em %d ms (tentativa %d/%d).",
             delay_ms, s_reconnect_count.load() + 1, MAX_RECONNECT_ATTEMPTS);
}

static void mqtt_event_handler(const gov_mqtt_event_t* event) {

    switch (event->id) {

        case GOV_MQTT_CONNECTED:
            GLOGI(TAG, "Conectado ao Broker MQTT com sucesso!");
            s_is_connected    = true;
            s_connect_failed  = false;
            s_reconnect_count = 0;
            s_low_mem_fails   = 0;
            s_error_reported  = false;
            s_reconnect_at_us = 0;
            // primeira conexao do boot sempre passa pelo BOOT_AUDIT (subscribe + validacao do fw),
            // mesmo que o broker tenha caido antes e o estado ja esteja em ERROR
            // the main loop runs it: a transition from here could be overwritten by the state it is in
            if (!s_boot_audited.exchange(true)) {
                s_audit_pending = true;
            } else {
                resubscribe_all();
                AppState::resolveError(ErrorCode::MQTT_DISCONNECTED);
                AppState::transition(DeviceState::ERROR, {TAG, "mqtt_event_handler"});
            }
            break;

        case GOV_MQTT_DISCONNECTED:
            GLOGW(TAG, "Desconectado do Broker MQTT.");
            s_is_connected   = false;
            if (s_planned_drop.exchange(false)) {
                s_reconnect_at_us = gov::now_us();
                break;
            }
            s_connect_failed = true;
            schedule_reconnect();
            break;

        case GOV_MQTT_PUBLISHED:
            s_last_acked_id = event->msg_id;
            s_ack_sem.give();
            break;

        case GOV_MQTT_DATA: {
            std::string topic(event->topic, event->topic_len);
            std::string payload(event->data, event->data_len);

            GLOGI(TAG, "Comando recebido — tópico: %s (%d bytes)", topic.c_str(), (int)event->data_len);

            if (s_message_callback) {
                s_message_callback(topic, payload);
            }
            break;
        }

        case GOV_MQTT_ERROR: {
            int rcode = event->connect_rc;
            GLOGE(TAG, "Erro no cliente MQTT (connect_return_code: %d).", rcode);

            // CONNECTION_REFUSED_NOT_AUTHORIZED = 5, BAD_USERNAME = 4 → JWT invalido/expirado
            if (rcode == 4 || rcode == 5) {
                GLOGW(TAG, "Auth rejeitada pelo broker — invalidando cache JWT.");
                AuthManager::invalidateCache();
            }

            s_is_connected   = false;
            s_connect_failed = true;
            schedule_reconnect();
            break;
        }

        default:
            break;
    }
}

void MqttManager::init_mqtt(void) {

    if (s_started) {
        GLOGW(TAG, "MQTT client already initialized, ignoring.");
        return;
    }

    if (!AuthManager::isProvisioned()) {
        GLOGE(TAG, "Device nao provisionado — sem credenciais Keycloak na NVS.");
        AppState::setError(
            ErrorCode::CERT_MISSING,   // reusa código existente pra "credencial ausente"
            "Device nao provisionado (credentials ausentes)",
            {TAG, "init_mqtt"}
        );
        return;
    }

    // started before the token: it also retries the token when Keycloak is away
    if (!s_worker_started) {
        s_worker_started = gov::start_thread("mqtt_worker", WORKER_STACK_SIZE, 5, mqtt_worker_task, nullptr);
    }

    s_current_jwt = AuthManager::getJwt();
    if (s_current_jwt.empty()) {
        if (!s_jwt_pending) GLOGE(TAG, "Sem JWT: o worker tenta de novo a cada %us", (unsigned)gov::config().jwt_retry_s);
        s_jwt_pending = true;
        return;
    }
    s_jwt_pending = false;

    s_device_id = AuthManager::getDeviceId();
    if (s_device_id.empty()) {
        GLOGE(TAG, "deviceId ausente na NVS — abortando init MQTT");
        return;
    }

    GLOGI(TAG, "JWT obtido (%u chars) + deviceId=%s. Preparando conexao MQTT...",
             (unsigned)s_current_jwt.size(), s_device_id.c_str());

    gov_mqtt_config_t cfg = make_config();
    if (!gov::port().mqtt_start(&cfg, mqtt_event_handler)) {
        GLOGE(TAG, "Falha ao iniciar o cliente MQTT.");
        AppState::setError(ErrorCode::MQTT_INIT_FAIL, "mqtt_start falhou", {TAG, "init_mqtt"});
        return;
    }
    s_started = true;

    // Preventive JWT refresh. Effective margin = min(configured margin, 20% of the TTL)
    int remaining = AuthManager::getJwtRemainingSeconds();
    int margin_eff = AuthManager::renewalMarginSeconds();
    int refresh_at = remaining - margin_eff;
    if (refresh_at < 60) refresh_at = 60;  // piso: nunca refresh sub-1min

    s_refresh_period_us = (int64_t)refresh_at * 1000000LL;
    s_refresh_at_us     = gov::now_us() + s_refresh_period_us;
    GLOGI(TAG, "Refresh preventivo de JWT agendado a cada %ds (TTL=%ds, MARGIN=%ds).",
             refresh_at, remaining, gov::config().token_margin_s);
}

void MqttManager::publish(const uint8_t* data, size_t len, const char* topic, int qos) {
    if (!s_started) {
        GLOGW(TAG, "publish() chamado antes de init_mqtt().");
        return;
    }

    int msg_id = gov::port().mqtt_publish(topic, data, len, qos);

    GLOGI(TAG, "Publicado (msg_id=%d, %u bytes, qos=%d) no tópico [%s]",
             msg_id, (unsigned)len, qos, topic);
}

bool MqttManager::publishConfirmed(const uint8_t* data, size_t len, const char* topic, int timeout_ms) {
    if (!s_started || !s_is_connected) return false;
    s_ack_sem.take(0);

    int msg_id = gov::port().mqtt_publish(topic, data, len, 1);
    if (msg_id <= 0) return false;

    // the PUBACK may arrive before this point, and other QoS 1 publishes also signal
    int64_t deadline = gov::now_us() + (int64_t)timeout_ms * 1000;
    while (s_last_acked_id != msg_id) {
        int64_t left_ms = (deadline - gov::now_us()) / 1000;
        if (left_ms <= 0) {
            GLOGW(TAG, "Sem PUBACK para msg_id=%d em %d ms [%s]", msg_id, timeout_ms, topic);
            return false;
        }
        s_ack_sem.take((uint32_t)left_ms);
    }
    GLOGI(TAG, "Publicado e confirmado (msg_id=%d, %u bytes, qos=1) no tópico [%s]",
             msg_id, (unsigned)len, topic);
    return true;
}

void MqttManager::subscribe(const std::string& topic, int qos) {

    if (!s_started) {
        GLOGE(TAG, "subscribe() chamado antes de init_mqtt().");
        return;
    }

    bool known = false;
    {
        gov::Lock l(s_subscriptions_mutex);
        for (const auto& [t, q] : s_subscriptions) known = known || t == topic;
        if (!known) s_subscriptions.emplace_back(topic, qos);
    }
    if (known) {
        GLOGW(TAG, "Tópico já registrado: %s", topic.c_str());
        return;
    }

    int msg_id = gov::port().mqtt_subscribe(topic.c_str(), qos);
    if (msg_id >= 0) {
        GLOGI(TAG, "Inscrito no tópico: %s (msg_id=%d)", topic.c_str(), msg_id);
    } else {
        GLOGE(TAG, "Falha ao inscrever no tópico: %s", topic.c_str());
        AppState::setError(
            ErrorCode::TOPIC_SUBSCRIBE_FAIL,
            "Falha ao subscrever: " + topic,
            {TAG, "subscribe"}
        );
    }
}

bool MqttManager::isConnected() {
    return s_is_connected;
}

void MqttManager::tryReconnect() {
    // no client yet (token failed at init): the worker retries it
    if (!s_started) return;
    s_reconnect_count = 0;
    schedule_reconnect();
}

bool MqttManager::unreachable() {
    return !s_is_connected && (s_jwt_pending || s_connect_failed);
}

bool MqttManager::waitingToken() { return s_jwt_pending; }

bool MqttManager::bootAuditPending() { return s_audit_pending; }

bool MqttManager::takeBootAudit() {
    return s_audit_pending.exchange(false);
}

void MqttManager::setCallback(MessageCallback cb) {
    s_message_callback = cb;
    GLOGI(TAG, "Callback de mensagens MQTT registrado.");
}

void MqttManager::destroy() {

    s_jwt_pending = false;   // about to sleep: no more token requests
    // closed to the other tasks first: a publish must not reach a client being destroyed
    if (!s_started.exchange(false)) { return; }
    s_is_connected    = false;
    s_reconnect_at_us = 0;
    s_refresh_at_us   = 0;
    gov::port().mqtt_stop();
    s_is_connected    = false;
    GLOGI(TAG, "MQTT_CLIENT destruído.");
}
