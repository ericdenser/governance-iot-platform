package com.eric.datalogger.service;

import org.slf4j.event.Level;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.Subscription;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

import com.eric.datalogger.model.TelemetryDTO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.lettuce.core.RedisBusyException;
import io.micrometer.core.instrument.Metrics;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import com.influxdb.exceptions.InfluxException;

@Service
@Slf4j
public class TelemetryStreamConsumer {
    
    private static final String STREAM = "stream:telemetry";
    private static final String GROUP = "datalogger-group";

    private static final int SWEEP_BATCH = 100;
    private static final long INFLUX_RETRY_MS = 1000;

    private static final int FLUSH_MAX_POINTS = 500;
    // Teto de lotes por sweep ao escoar o backlog depois de uma queda do Influx
    private static final int SWEEP_MAX_ROUNDS = 50;

    private final RedisConnectionFactory connectionFactory;
    private final StringRedisTemplate redisTemplate;
    private final InfluxService influxService;
    private final ObjectMapper objectMapper;

    private final String consumerName;
    private final Duration sweepMinIdle;

    // Buffer do micro-batch: acumula pontos e ACKs até o flush.
    private final Object bufferLock = new Object();
    private final List<TelemetryDTO> bufferDtos = new ArrayList<>();
    private final List<RecordId> bufferIds = new ArrayList<>();

    private volatile boolean influxDown = false;
    private volatile boolean stopping = false;

    private StreamMessageListenerContainer<String, MapRecord<String, String, String>> container;
    private Subscription subscription;

    public TelemetryStreamConsumer(RedisConnectionFactory connectionFactory, StringRedisTemplate redisTemplate,
                                    InfluxService influxService, ObjectMapper objectMapper,
                                    @Value("${app.streams.replica-id:0}") String replicaId,
                                    @Value("${app.streams.sweep-min-idle-ms:60000}") long sweepMinIdleMs) {

            this.connectionFactory = connectionFactory;
            this.redisTemplate = redisTemplate;
            this.influxService = influxService;
            this.objectMapper = objectMapper;
            this.consumerName = "datalogger-" + replicaId;
            this.sweepMinIdle = Duration.ofMillis(sweepMinIdleMs);
    }

    @PostConstruct
    public void start() {
        createGroupIfMissing();

        var options = StreamMessageListenerContainer
                    .StreamMessageListenerContainerOptions.builder()
                    .pollTimeout(Duration.ofMillis(1000))
                    .batchSize(100)
                    .build();

        container = StreamMessageListenerContainer.create(connectionFactory, options);
        
        subscription = StreamSubscriptions.subscribe(container, STREAM, GROUP, consumerName, this::handleRecord);

        container.start();
        log.info("Lendo telemetria em {}", STREAM);
    }

    private final AtomicLong written = new AtomicLong();
    private final AtomicLong discarded = new AtomicLong();
    private final AtomicLong lost = new AtomicLong();
    private boolean idle = false;

    // One line a minute instead of one per reading; when everything stops it says so once
    @Scheduled(fixedRate = 60_000, initialDelay = 60_000)
    void summary() {
        long w = written.getAndSet(0), d = discarded.getAndSet(0), l = lost.getAndSet(0);
        Metrics.counter("gov.readings", "result", "written").increment(w);
        Metrics.counter("gov.readings", "result", "discarded").increment(d);
        Metrics.counter("gov.readings", "result", "lost").increment(l);
        int waiting;
        synchronized (bufferLock) {
            waiting = bufferDtos.size();
        }
        boolean quiet = w + d + l + waiting == 0;
        if (quiet && !idle) log.info("Nenhuma leitura gravada no último minuto");
        if (!quiet) log.atLevel(d + l + waiting > 0 ? Level.WARN : Level.INFO)
            .log("Último minuto: {} leituras gravadas, {} descartadas, {} perdidas, {} esperando o Influx", w, d, l, waiting);
        idle = quiet;
    }

    private void handleRecord(MapRecord<String, String, String> record) {
        // same id the agent-mqtt gave this message
        MDC.put("trace", record.getValue().get("trace"));
        MDC.put("device", record.getValue().get("deviceId"));
        try {
            process(record);
        } finally {
            MDC.clear();
        }
    }

    private void process(MapRecord<String, String, String> record) {
        // Erro permanente (payload inválido) — ACK direto pra não voltar via sweep.
        TelemetryDTO dto;
        try {
            dto = objectMapper.readValue(record.getValue().get("payload"), TelemetryDTO.class);
        } catch (JsonProcessingException e) {
            discarded.incrementAndGet();
            log.warn("Leitura ilegível, descartada ({}): {}", record.getId(), e.getMessage());
            redisTemplate.opsForStream().acknowledge(GROUP, record);
            return;
        }
        if (dto.deviceId() == null || dto.deviceId().isBlank()) {
            discarded.incrementAndGet();
            log.warn("Leitura sem deviceId, descartada ({})", record.getId());
            redisTemplate.opsForStream().acknowledge(GROUP, record);
            return;
        }

        // Influx down: stop reading so the rest waits unread in the stream instead of piling delivery counts in the PEL
        if (!awaitInflux()) return;

        // Micro-batch: acumula e grava em lote (1 request HTTP por flush).
        // O ACK só acontece após o flush bem-sucedido — se o Influx cair,
        // as mensagens ficam no PEL e o sweep reentrega.
        synchronized (bufferLock) {
            bufferDtos.add(dto);
            bufferIds.add(record.getId());
            if (bufferDtos.size() >= FLUSH_MAX_POINTS) {
                flushLocked();
            }
        }
    }

    // Drena batches parciais quando o tráfego é baixo 
    @Scheduled(fixedDelay = 1000)
    public void flushBuffered() {
        synchronized (bufferLock) {
            if (!bufferDtos.isEmpty()) flushLocked();
        }
    }

    private void flushLocked() {
        // a failed batch stays in the buffer and is retried once Influx answers; the PEL only covers a crash
        if (influxDown) return;
        try {
            influxService.writeTelemetryBatch(bufferDtos);
            acknowledge(bufferIds);
            written.addAndGet(bufferDtos.size());
            clearBuffer(bufferDtos.size());
            markUp();
        } catch (InfluxUnavailableException e) {
            markDown(e.getMessage());
        } catch (Exception e) {
            // Um ponto invalido derruba o lote inteiro: grava um a um
            log.warn("InfluxDB recusou o lote de {} leituras, gravando uma a uma: {}", bufferDtos.size(), e.getMessage());
            writeOneByOne();
        }
    }

    private void writeOneByOne() {
        int done = 0;
        try {
            for (; done < bufferDtos.size(); done++) {
                TelemetryDTO dto = bufferDtos.get(done);
                try {
                    influxService.writeTelemetryBatch(List.of(dto));
                    written.incrementAndGet();
                } catch (InfluxUnavailableException e) {
                    // caiu no meio: o que falta fica no buffer
                    markDown(e.getMessage());
                    return;
                } catch (Exception e) {
                    discarded.incrementAndGet();
                    // a refused value is one line; anything else is a bug and keeps its stack trace
                    log.error("Leitura não gravada, descartada ({}), device {}: {}", bufferIds.get(done), dto.deviceId(), e.getMessage(),
                            e instanceof InfluxException ? null : e);
                }
            }
        } finally {
            acknowledge(new ArrayList<>(bufferIds.subList(0, done)));
            clearBuffer(done);
        }
    }

    private void clearBuffer(int count) {
        bufferDtos.subList(0, count).clear();
        bufferIds.subList(0, count).clear();
    }

    private void acknowledge(List<RecordId> ids) {
        if (ids.isEmpty()) return;
        redisTemplate.opsForStream().acknowledge(STREAM, GROUP, ids.toArray(RecordId[]::new));
    }

    // Blocks the reader until Influx answers; false only on shutdown (the record stays in the PEL)
    private boolean awaitInflux() {
        while (influxDown && !stopping) {
            if (influxService.isUp()) {
                markUp();
            } else {
                try {
                    Thread.sleep(INFLUX_RETRY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return !stopping;
    }

    // Loga so na transicao, nao a cada mensagem
    private void markDown(String reason) {
        if (!influxDown) log.error("InfluxDB fora do ar, as leituras esperam no Redis até ele voltar: {}", reason);
        influxDown = true;
    }

    private void markUp() {
        if (influxDown) log.info("InfluxDB voltou, gravando as leituras que esperavam");
        influxDown = false;
    }

    @Scheduled(fixedDelay = 10000)
    public void probeInflux() {
        if (influxDown && influxService.isUp()) markUp();
    }

    private void createGroupIfMissing() {
        // SOLUCAO encontrada no Medium para criar stream caso nao exista, legado
        // if (!redisTemplate.hasKey(STREAM)) {
        //     RedisAsyncCommands commands = (RedisAsyncCommands) redisTemplate
        //                                                     .getConnectionFactory()
        //                                                     .getConnection()
        //                                                     .getNativeConnection();
        //     CommandArgs<String, String> args = new CommandArgs<>(StringCodec.UTF8)
        //                             .add(CommandKeyword.CREATE)
        //                             .add(STREAM)
        //                             .add(GROUP)
        //                             .add("0")
        //                             .add("MKSTREAM");
        //     commands.dispatch(CommandType.XGROUP, new StatusOutput<>(StringCodec.UTF8), args);
        // } else {
            try {
                // comando createGroup ja cria stream caso ainda nao exista
                redisTemplate.opsForStream().createGroup(STREAM, ReadOffset.from("0"), GROUP);
                log.debug("Consumer group criado: {}", GROUP);
            } catch (RedisSystemException e) {
                if (e.getCause() instanceof RedisBusyException) {
                    log.debug("Consumer group {} ja existe", GROUP);
                } else {
                    log.warn("Erro ao criar consumer group: {}", e.getMessage());
                }
            }
        
    }


    @Scheduled(fixedDelayString = "${app.streams.sweep-interval-ms:60000}", initialDelay = 15000)
    public void sweepPendingMessages() {
        // Com o Influx fora, reentregar so somaria entregas ate virar poison
        if (influxDown) return;
        try {
            int total = 0;
            for (int round = 0; round < SWEEP_MAX_ROUNDS && !influxDown; round++) {
                int claimed = sweepRound();
                if (claimed == 0) break;
                total += claimed;
                flushBuffered();
            }
            if (total > 0) {
                log.info("{} leitura(s) que estavam presas foram reprocessadas", total);
            }
        } catch (Exception e) {
            log.warn("Busca por leituras presas falhou: {}", e.getMessage());
        }
    }

    // Um lote do PEL. Retorna quantas entradas saíram do PEL ou foram reprocessadas.
    private int sweepRound() {
        StreamOperations<String, String, String> ops = redisTemplate.opsForStream();
        PendingMessages pending = ops.pending(STREAM, GROUP, Range.unbounded(), SWEEP_BATCH);
        if (pending == null || pending.isEmpty()) return 0;

        // No poison limit: bad payloads and bad points are dropped on the spot, so a redelivery only means Influx failed
        List<RecordId> toClaim = new ArrayList<>();
        for (PendingMessage pm : pending) {
            if (pm.getElapsedTimeSinceLastDelivery().compareTo(sweepMinIdle) < 0) continue;
            toClaim.add(pm.getId());
        }
        if (toClaim.isEmpty()) return 0;

        List<MapRecord<String, String, String>> claimed = ops.claim(STREAM, GROUP, consumerName,
                XClaimOptions.minIdle(sweepMinIdle).ids(toClaim));

        // id asked for but not returned = trimmed from the stream before it was written: lost, ACK only clears the PEL
        Set<RecordId> returned = new HashSet<>();
        for (MapRecord<String, String, String> record : claimed) {
            returned.add(record.getId());
        }
        List<RecordId> trimmed = toClaim.stream().filter(id -> !returned.contains(id)).toList();
        if (!trimmed.isEmpty()) {
            lost.addAndGet(trimmed.size());
            log.error("{} leituras saíram do Redis antes de gravadas no InfluxDB e foram perdidas (primeira {})",
                    trimmed.size(), trimmed.get(0));
            ops.acknowledge(STREAM, GROUP, trimmed.toArray(RecordId[]::new));
        }

        claimed.forEach(this::handleRecord);
        return toClaim.size();
    }

    @PreDestroy
    public void stop() {
        stopping = true;
        if (subscription != null) subscription.cancel();
        if (container != null) container.stop();
        // drena o que sobrou no buffer; se falhar, o PEL cobre no próximo boot
        flushBuffered();
    }


    
}
