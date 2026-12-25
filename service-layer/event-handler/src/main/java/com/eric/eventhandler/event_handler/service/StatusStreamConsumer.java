package com.eric.eventhandler.event_handler.service;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.TransactionException;
import org.springframework.dao.DataAccessException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.Subscription;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.eric.eventhandler.event_handler.model.dto.StatusDTO;
import com.eric.eventhandler.event_handler.repository.EventLogRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.lettuce.core.RedisBusyException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class StatusStreamConsumer {
    
    private static final String STREAM = "stream:status";
    private static final String GROUP = "eventhandler-group";

    private static final int SWEEP_BATCH = 100;
    private static final long MAX_DELIVERIES = 5;
    private static final Duration SWEEP_MIN_IDLE = Duration.ofSeconds(60);

    private final ObjectMapper objectMapper;
    private final EventLogRepository eventLogRepository;
    private final StringRedisTemplate redisTemplate;
    private final RedisConnectionFactory redisConnectionFactory;
    private final EventManagerService eventManagerService;

    private final String consumerName;
    private final long infraRetryMs;
    private volatile boolean stopping = false;

    private StreamMessageListenerContainer<String, MapRecord<String, String, String>> container;
    private Subscription subscription;


    public StatusStreamConsumer(EventLogRepository eventLogRepository, RedisConnectionFactory redisConnectionFactory, StringRedisTemplate redisTemplate, EventManagerService eventManagerService, ObjectMapper objectMapper,
                                @Value("${app.streams.replica-id:0}") String replicaId,
                                @Value("${app.streams.infra-retry-ms:1000}") long infraRetryMs) {
        this.objectMapper = objectMapper;
        this.eventLogRepository = eventLogRepository;
        this.redisTemplate = redisTemplate;
        this.redisConnectionFactory = redisConnectionFactory;
        this.eventManagerService = eventManagerService;
        this.consumerName = "eventhandler-status-" + replicaId;
        this.infraRetryMs = infraRetryMs;
    }

    @PostConstruct
    private void start() {
        createGroupIfMissing();

        var options = StreamMessageListenerContainer
                    .StreamMessageListenerContainerOptions.builder()
                    .pollTimeout(Duration.ofMillis(1000))
                    .batchSize(100)
                    .build();

        container = StreamMessageListenerContainer.create(redisConnectionFactory, options);

        subscription = StreamSubscriptions.subscribe(container, STREAM, GROUP, consumerName, this::handleRecord);
        
        container.start();
        log.info("Lendo status dos devices em {}", STREAM);
    }

    void handleRecord(MapRecord<String, String, String> record) {
        MessageLog.with(record, () -> process(record));
    }

    private void process(MapRecord<String, String, String> record) {
        String messageId = record.getId().getValue();

        // Erro permanente (payload inválido) — retentar nunca vai dar certo,
        // então ACK direto pra mensagem não voltar via sweep.
        StatusDTO dto;
        try {
            dto = objectMapper.readValue(record.getValue().get("payload"), StatusDTO.class);
        } catch (JsonProcessingException e) {
            log.warn("Status ilegível, descartado ({}): {}", messageId, e.getMessage());
            redisTemplate.opsForStream().acknowledge(GROUP, record);
            return;
        }
        if (dto.deviceId() == null || dto.deviceId().isBlank()) {
            log.warn("Status sem deviceId, descartado ({}), mac {}", messageId, dto.mac());
            redisTemplate.opsForStream().acknowledge(GROUP, record);
            return;
        }

        // Database or Redis down: retry this same record (keeps each device's order) instead of the PEL, where it would become poison
        boolean warned = false;
        while (!stopping) {
            try {
                if (eventLogRepository.existsBySourceMessageId(messageId)) {
                    log.debug("Msg {} already processed, skipping", messageId);
                    eventManagerService.remember(dto);
                } else {
                    eventManagerService.handleStatus(dto, messageId);
                }
                redisTemplate.opsForStream().acknowledge(GROUP, record);
                if (warned) log.info("Banco e Redis voltaram, status em dia de novo");
                return;
            } catch (DataIntegrityViolationException e) {
                // a value the database refuses is not an outage: goes to the PEL, the next ones go on
                log.error("O banco recusou este status, nova tentativa em 1 min ({}): {}", messageId, e.getMostSpecificCause().getMessage());
                return;
            } catch (DataAccessException | TransactionException e) {
                if (!warned) log.error("Banco ou Redis fora do ar, status dos devices esperando: {}", e.getMessage());
                warned = true;
                pause();
            } catch (Exception e) {
                // unexpected (a bug): left in the PEL for the sweep, which drops it after MAX_DELIVERIES
                log.error("Falha ao processar status, nova tentativa em 1 min ({})", messageId, e);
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
            redisTemplate.opsForStream().createGroup(STREAM, ReadOffset.from("0"), GROUP);
            log.debug("Consumer group {} criado em {}", GROUP, STREAM);
        } catch (RedisSystemException e) {
            if (e.getCause() instanceof RedisBusyException) {
                log.debug("Consumer group {} already exists in {}", GROUP, STREAM);
            } else {
                log.warn("Erro ao criar consumer group: {}", e.getMessage());
            }
        }
    }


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
                    log.error("Status descartado depois de {} tentativas ({})", pm.getTotalDeliveryCount(), pm.getId());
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
                log.info("{} status que estavam presos foram reprocessados", claimed.size());
            }
        } catch (Exception e) {
            log.warn("Busca por status presos falhou: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        stopping = true;
        if (subscription != null) subscription.cancel();
        if (container != null) container.stop();
    }
}
