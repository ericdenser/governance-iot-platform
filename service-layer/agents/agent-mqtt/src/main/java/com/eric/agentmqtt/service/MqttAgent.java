package com.eric.agentmqtt.service;

import org.slf4j.event.Level;
import java.time.Duration;
import java.time.Instant;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.Resource;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.stereotype.Service;

import javax.net.ssl.*;
import java.io.InputStream;
import java.security.KeyStore;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Service
public class MqttAgent {


    private final DeviceMessageHandler messageHandler;
    private final OAuth2AuthorizedClientManager auth2AuthorizedClientManager;

    public MqttAgent(DeviceMessageHandler messageHandler, OAuth2AuthorizedClientManager auth2AuthorizedClientManager) {
        this.messageHandler = messageHandler;
        this.auth2AuthorizedClientManager = auth2AuthorizedClientManager;
    }

    @Value("${mqtt.broker-url}")
    private String brokerUrl;

    @Value("${mqtt.client-id}")
    private String clientId;

    @Value("${mqtt.topic}")
    private String topic;

    @Value("${mqtt.error-topic}")
    private String errorTopic;

    @Value("${mqtt.telemetry-topic}")
    private String telemetryTopic;

    @Value("${mqtt.password}")
    private String mqttDummyPassword;

    @Value("${mqtt.jwt-refresh-margin-s}")
    private long jwtRefreshMarginS;

    private MqttClient client;
    private final AtomicBoolean isConnecting = new AtomicBoolean(false);
    private final ScheduledExecutorService refreshExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "MqttJwtRefreshThread");
                t.setDaemon(true);
                return t;
            });
    private volatile ScheduledFuture<?> refreshTask;
    // The JWT is renewed every few minutes: only an unplanned reconnection is worth a line
    private volatile boolean plannedReconnect = false;
    // Redis down: wait before reconnecting, or the redelivered message fails again in a tight loop
    private static final long REDIS_RETRY_MS = 5000;
    private volatile long reconnectNotBefore = 0;



    private OAuth2AccessToken fetchJwt() {
        OAuth2AuthorizeRequest req = OAuth2AuthorizeRequest
                    .withClientRegistrationId("govapi")
                    .principal("agent-mqtt")
                    .build();
        OAuth2AuthorizedClient auth = auth2AuthorizedClientManager.authorize(req);
        if (auth == null) {
            throw new IllegalStateException("Falha ao obter JWT do Keycloak (client 'govapi' não autorizado");
        }
        return auth.getAccessToken();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        try {
            client = new MqttClient(brokerUrl, clientId, new MemoryPersistence());

            client.setCallback(new MqttCallback() {
                @Override
                public void connectionLost(Throwable cause) {
                    log.error("Conexão com o broker perdida, reconectando: {}",
                            cause != null ? cause.getMessage() : "motivo desconhecido");
                    startConnectionRoutine();
                }



                // Paho sends the PUBACK only when this returns; throwing drops the connection and the broker redelivers
                @Override
                public void messageArrived(String topic, MqttMessage message) {
                    log.debug("Mensagem recebida em [{}]: {} bytes", topic, message.getPayload().length);
                    try {
                        messageHandler.handle(topic, message.getPayload());
                    } catch (StreamPublishException e) {
                        reconnectNotBefore = System.currentTimeMillis() + REDIS_RETRY_MS;
                        throw e;
                    }
                }

                @Override
                public void deliveryComplete(IMqttDeliveryToken token) {}
            });

            startConnectionRoutine();

        } catch (MqttException e) {
            log.error("Agent não iniciou o cliente MQTT: {}", e.getMessage(), e);
        }
    }

    private void startConnectionRoutine() {
        if (isConnecting.compareAndSet(false, true)) {
            Thread t = new Thread(this::connectWithRetry, "MqttConnectionThread");
            t.setDaemon(true);
            t.start();
        }
    }

    private void connectWithRetry() {
        while (client != null && !client.isConnected()) {
            try {
                long wait = reconnectNotBefore - System.currentTimeMillis();
                if (wait > 0) Thread.sleep(wait);
                log.debug("Obtendo JWT do Keycloak e conectando em {}", brokerUrl);
                OAuth2AccessToken token = fetchJwt();
                MqttConnectOptions options = new MqttConnectOptions();
                // Sessao persistente: o broker guarda as mensagens QoS 1 enquanto o agent reconecta (refresh do JWT)
                options.setCleanSession(false);
                options.setConnectionTimeout(10);
                options.setAutomaticReconnect(false);
                options.setUserName(token.getTokenValue());
                options.setPassword(mqttDummyPassword.toCharArray());
                client.connect(options);
                log.atLevel(plannedReconnect ? Level.DEBUG : Level.INFO).log("Conectado ao broker {}", brokerUrl);
                plannedReconnect = false;
                // QoS 1 on all three: the persistent session keeps what arrives while the agent reconnects (JWT refresh)
                client.subscribe(new String[]{topic, errorTopic, telemetryTopic}, new int[]{1, 1, 1});
                scheduleJwtRefresh(token.getExpiresAt());
                isConnecting.set(false);
                return;
            } catch (Exception e) {
                plannedReconnect = false;
                log.error("Sem conexão com o broker, nova tentativa em 10s: {}", e.getMessage());
                try {
                    Thread.sleep(10000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    isConnecting.set(false);
                    return;
                }
            }
        }
        isConnecting.set(false);
    }

    public void publish(String topic, String payload, int qos, boolean retained) {
        if (client == null || !client.isConnected()) {
            throw new IllegalStateException("MQTT client not connected");
        }
        try {
            MqttMessage msg = new MqttMessage(payload.getBytes());
            msg.setQos(qos);
            msg.setRetained(retained);
            client.publish(topic, msg);
            // never the payload: commands can carry a Wi-Fi password
            log.info("Comando entregue ao broker para o device ({} bytes)", payload.length());
        } catch (MqttException e) {
            throw new RuntimeException("Falha MQTT publish", e);
        }
    }

    // O broker congela o JWT enviado como username no CONNECT e o reaproveita em
    // todo ACL check enquanto a conexão viver — reconectar antes do token expirar
    // é o que impede o govApi de receber Bearer vencido nos callbacks de ACL.
    private void scheduleJwtRefresh(Instant expiresAt) {
        if (refreshExecutor.isShutdown()) {
            log.error("Renovação do JWT parou, encerrando para o container reiniciar");
            System.exit(1);
        }
        if (refreshTask != null) {
            refreshTask.cancel(false);
        }
        long delayS = 30;
        if (expiresAt != null) {
            delayS = Math.max(Duration.between(Instant.now(), expiresAt).getSeconds() - jwtRefreshMarginS, 30);
        }
        log.debug("Próxima renovação do JWT em {}s", delayS);
        refreshTask = refreshExecutor.schedule(this::refreshJwtAndReconnect, delayS, TimeUnit.SECONDS);
    }

    private void refreshJwtAndReconnect() {
        plannedReconnect = true;
        log.debug("Reconectando ao broker com um JWT novo");
        try {
            if (client != null && client.isConnected()) {
                client.disconnect();
            }
        } catch (MqttException e) {
            log.warn("Falha ao desconectar para renovar o JWT: {}", e.getMessage());
        }
        startConnectionRoutine();
    }

    @PreDestroy
    public void shutdown() {
        refreshExecutor.shutdownNow();
        try {
            if (client != null && client.isConnected()) {
                client.disconnect();
                log.info("Desconectado do broker");
            }
        } catch (MqttException e) {
            log.warn("Erro ao desconectar: {}", e.getMessage());
        }
    }
}
