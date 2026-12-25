package com.eric.governanceApi.governanceApi.error.service;

import com.eric.governanceApi.governanceApi.shared.stream.StreamSubscriptions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.Subscription;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;
import com.eric.governanceApi.governanceApi.shared.web.RequestTrace;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

// Consome stream:error do Redis e delega ao ErrorDispatcherService.
@Service
@Slf4j
public class ErrorStreamConsumer {

    private static final String STREAM = "stream:error";
    private static final String GROUP = "errorhandler-group";
    private static final Duration DEDUPE_TTL = Duration.ofHours(1);

    private static final int SWEEP_BATCH = 100;
    private static final long MAX_DELIVERIES = 5;
    private static final Duration SWEEP_MIN_IDLE = Duration.ofSeconds(60);

    private final RedisConnectionFactory connectionFactory;
    private final StringRedisTemplate redisTemplate;
    private final ErrorDispatcherService errorDispatcherService;
    private final ObjectMapper objectMapper;

    // Estável entre restarts (sem PID) — herda o próprio PEL ao subir de novo.
    private final String consumerName;
    private final long infraRetryMs;
    private volatile boolean stopping = false;

    private StreamMessageListenerContainer<String, MapRecord<String, String, String>> container;
    private Subscription subscription;

    public ErrorStreamConsumer(RedisConnectionFactory connectionFactory,
                               StringRedisTemplate redisTemplate,
                               ErrorDispatcherService errorDispatcherService,
                               ObjectMapper objectMapper,
                               @Value("${app.streams.replica-id:0}") String replicaId,
                               @Value("${app.streams.infra-retry-ms:1000}") long infraRetryMs) {
        this.connectionFactory = connectionFactory;
        this.redisTemplate = redisTemplate;
        this.errorDispatcherService = errorDispatcherService;
        this.objectMapper = objectMapper;
        this.consumerName = "govapi-error-" + replicaId;
        this.infraRetryMs = infraRetryMs;
    }

    @PostConstruct
    public void start() {
        createGroupIfMissing();

        var options = StreamMessageListenerContainer
                .StreamMessageListenerContainerOptions.builder()
                .pollTimeout(Duration.ofMillis(1000))
                .batchSize(50)
                .build();

        container = StreamMessageListenerContainer.create(connectionFactory, options);

        subscription = StreamSubscriptions.subscribe(container, STREAM, GROUP, consumerName, this::handleRecord);

        container.start();
        log.info("ErrorStreamConsumer iniciado: stream={} group={} consumer={}",
                STREAM, GROUP, consumerName);
    }

    void handleRecord(MapRecord<String, String, String> record) {
        // same id the agent-mqtt gave this message
        MDC.put(RequestTrace.KEY, record.getValue().get("trace"));
        MDC.put("device", record.getValue().get("deviceId"));
        try {
            process(record);
        } finally {
            MDC.clear();
        }
    }

    private void process(MapRecord<String, String, String> record) {
        String messageId = record.getId().getValue();
        String dedupeKey = "dedupe:error:" + messageId;

        // Erro permanente (payload inválido) — ACK direto pra não voltar via sweep.
        DeviceErrorDTO dto;
        try {
            dto = objectMapper.readValue(record.getValue().get("payload"), DeviceErrorDTO.class);
        } catch (JsonProcessingException e) {
            log.warn("Payload error inválido, descartando id={}: {}", messageId, e.getMessage());
            redisTemplate.opsForStream().acknowledge(GROUP, record);
            return;
        }

        // Database or Redis down: retry this same record instead of the PEL, where it would become poison
        boolean warned = false;
        while (!stopping) {
            try {
                // marked only after a successful save, so a failed attempt never looks done
                if (redisTemplate.opsForValue().get(dedupeKey) != null) {
                    log.debug("Msg error {} já processada, skipping", messageId);
                } else {
                    errorDispatcherService.dispatch(dto);
                    redisTemplate.opsForValue().set(dedupeKey, "1", DEDUPE_TTL);
                }
                redisTemplate.opsForStream().acknowledge(GROUP, record);
                if (warned) log.info("Erro de device voltou a ser processado id={}", messageId);
                return;
            } catch (DataAccessException | TransactionException e) {
                if (!warned) log.error("Banco ou Redis fora, erro de device id={} aguardando: {}", messageId, e.getMessage());
                warned = true;
                pause();
            } catch (Exception e) {
                // unexpected (a bug): left in the PEL for the sweep, which drops it after MAX_DELIVERIES
                log.error("Falha processando error id={}: {}", messageId, e.getMessage());
                return;
            }
        }
    }

    private void pause() {
        try {
            Thread.sleep(infraRetryMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopping = true;
        }
    }

    private void createGroupIfMissing() {
        try {
            redisTemplate.execute((RedisCallback<Object>) connection ->
                connection.execute("XGROUP",
                    "CREATE".getBytes(),
                    STREAM.getBytes(),
                    GROUP.getBytes(),
                    "0".getBytes(),
                    "MKSTREAM".getBytes()
                )
            );
            log.info("Consumer group criado (com MKSTREAM): {}", GROUP);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (msg.contains("BUSYGROUP")) {
                log.debug("Consumer group {} já existe", GROUP);
            } else {
                log.warn("Erro ao criar consumer group: {}", msg);
            }
        }
    }

    /**
     * Recupera mensagens presas no PEL (entregues sem ACK). Poison messages (> MAX_DELIVERIES)
     * são descartadas com ACK.
     */
    @Scheduled(fixedDelayString = "${app.streams.sweep-interval-ms:60000}", initialDelay = 15000)
    public void sweepPendingMessages() {
        try {
            StreamOperations<String, String, String> ops = redisTemplate.opsForStream();
            PendingMessages pending = ops.pending(STREAM, GROUP, Range.unbounded(), SWEEP_BATCH);
            if (pending == null || pending.isEmpty()) return;

            List<RecordId> toClaim = new ArrayList<>();
            for (PendingMessage pm : pending) {
                if (pm.getElapsedTimeSinceLastDelivery().compareTo(SWEEP_MIN_IDLE) < 0) continue;
                if (pm.getTotalDeliveryCount() > MAX_DELIVERIES) {
                    log.error("Msg {} descartada após {} entregas (poison)", pm.getId(), pm.getTotalDeliveryCount());
                    ops.acknowledge(STREAM, GROUP, pm.getId());
                    continue;
                }
                toClaim.add(pm.getId());
            }
            if (toClaim.isEmpty()) return;

            List<MapRecord<String, String, String>> claimed = ops.claim(STREAM, GROUP, consumerName,
                    XClaimOptions.minIdle(SWEEP_MIN_IDLE).ids(toClaim));

            // id pedido mas não retornado = entrada já trimada do stream (MAXLEN) — ACK limpa o PEL
            Set<RecordId> returned = new HashSet<>();
            for (MapRecord<String, String, String> record : claimed) {
                returned.add(record.getId());
            }
            for (RecordId id : toClaim) {
                if (!returned.contains(id)) ops.acknowledge(STREAM, GROUP, id);
            }

            claimed.forEach(this::handleRecord);
            if (!claimed.isEmpty()) {
                log.info("PEL sweep: {} mensagens reivindicadas e reprocessadas em {}", claimed.size(), STREAM);
            }
        } catch (Exception e) {
            log.warn("PEL sweep falhou em {}: {}", STREAM, e.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        stopping = true;
        if (subscription != null) subscription.cancel();
        if (container != null) container.stop();
    }
}
