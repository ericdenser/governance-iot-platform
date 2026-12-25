package com.eric.eventhandler.event_handler.service;

import org.springframework.core.NestedExceptionUtils;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedRuntimeException;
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

import com.eric.eventhandler.event_handler.enums.DeviceState;
import com.eric.eventhandler.event_handler.enums.EventType;
import com.eric.eventhandler.event_handler.model.entity.DeviceEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

// Projeta stream:status e stream:telemetry no Redis Hash "device:{id}:last".
// govApi consulta HGETALL pra retornar lastSeen/lat/lon/status.
// hotstate
@Service
@Slf4j
public class HotStateProjector {

    private static final String TEMP_HIGH_KEY = "health:temp_high_c";

    private static final String GROUP = "hotstate-group";
    private static final String STREAM_STATUS = "stream:status";
    private static final String STREAM_TELEMETRY = "stream:telemetry";
    private static final String HASH_PREFIX = "device:";
    private static final String HASH_SUFFIX = ":last";

    // Canal de broadcast do estado ao vivo pra SSE do govApi
    // Após cada HSET, publicamos o estado completo agregado do device
    private static final String CHANNEL_DEVICE_LIVE = "channel:device-live";

    private static final int SWEEP_BATCH = 100;
    private static final long MAX_DELIVERIES = 5;
    private static final Duration SWEEP_MIN_IDLE = Duration.ofSeconds(60);

    private final RedisConnectionFactory connectionFactory;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final HealthEvaluator healthEvaluator;
    private final EventDispatcher eventDispatcher;

    // Estável entre restarts (sem PID) — herda o próprio PEL ao subir de novo.
    private final String consumerName;

    private StreamMessageListenerContainer<String, MapRecord<String, String, String>> container;
    private Subscription statusSubscription;
    private Subscription telemetrySubscription;

    public HotStateProjector(RedisConnectionFactory connectionFactory,
                             StringRedisTemplate redisTemplate,
                             ObjectMapper objectMapper,
                             HealthEvaluator healthEvaluator,
                             EventDispatcher eventDispatcher,
                             @Value("${app.streams.replica-id:0}") String replicaId) {
        this.connectionFactory = connectionFactory;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.healthEvaluator = healthEvaluator;
        this.eventDispatcher = eventDispatcher;
        this.consumerName = "eventhandler-hotstate-" + replicaId;
    }

    @PostConstruct
    public void start() {
        ensureGroup(STREAM_STATUS);
        ensureGroup(STREAM_TELEMETRY);

        var options = StreamMessageListenerContainer
                .StreamMessageListenerContainerOptions.builder()
                .pollTimeout(Duration.ofMillis(1000))
                .batchSize(100)
                .build();

        container = StreamMessageListenerContainer.create(connectionFactory, options);

        statusSubscription = StreamSubscriptions.subscribe(container, STREAM_STATUS, GROUP, consumerName, this::handleStatus);

        telemetrySubscription = StreamSubscriptions.subscribe(container, STREAM_TELEMETRY, GROUP, consumerName, this::handleTelemetry);

        container.start();
        log.info("Atualizando o estado ao vivo dos devices");
    }

    void handleStatus(MapRecord<String, String, String> record) {
        MessageLog.with(record, () -> projectStatus(record));
    }

    void handleTelemetry(MapRecord<String, String, String> record) {
        MessageLog.with(record, () -> projectTelemetry(record));
    }

    private void projectStatus(MapRecord<String, String, String> record) {
        String payload = record.getValue().get("payload");
        String envelopeTimestamp = record.getValue().get("timestamp");
        Map<String, Object> dto = parseOrDiscard(payload, record);
        if (dto == null) return;
        try {
            String deviceId = strOrNull(dto.get("deviceId"));
            if (deviceId == null) {
                redisTemplate.opsForStream().acknowledge(GROUP, record);
                return;
            }

            long statusMs = readingMillis(dto.get("deviceTimestamp"), envelopeTimestamp);
            List<Object> current = redisTemplate.opsForHash().multiGet(hashKey(deviceId), List.of("last_seen", "status_ts"));
            Long storedStatus = toLong(current.get(1));
            // a late redelivery (PEL sweep) must not bring back an older status
            if (storedStatus != null && statusMs < storedStatus) {
                log.debug("Status mais antigo que o do hot state, ignorado id={} device={}", record.getId(), deviceId);
                redisTemplate.opsForStream().acknowledge(GROUP, record);
                return;
            }

            Map<String, String> fields = new HashMap<>();
            if (isNewer(envelopeTimestamp, current.get(0))) fields.put("last_seen", envelopeTimestamp);
            fields.put("status_ts", String.valueOf(statusMs));
            Object status = dto.get("status");
            if (status != null) {
                // Vem como número do protobuf ("5"); converte pro vocabulário do CMDB
                String mapped = toCmdbStatus(DeviceState.fromValue(String.valueOf(status)));
                if (mapped != null) fields.put("status", mapped);
            }

            redisTemplate.opsForHash().putAll(hashKey(deviceId), fields);
            publishLive(deviceId);
            redisTemplate.opsForStream().acknowledge(GROUP, record);
        } catch (Exception e) {
            // an outage is one line; anything else is a bug and keeps its stack trace
            log.error("Estado ao vivo não atualizado pelo status, nova tentativa em 1 min ({}): {}", record.getId(), e.getMessage(),
                    e instanceof NestedRuntimeException ? null : e);
            // sem ACK -> reentrega
        }
    }

    private void projectTelemetry(MapRecord<String, String, String> record) {
        String payload = record.getValue().get("payload");
        String envelopeTimestamp = record.getValue().get("timestamp");
        Map<String, Object> dto = parseOrDiscard(payload, record);
        if (dto == null) return;
        try {
            String deviceId = strOrNull(dto.get("deviceId"));
            if (deviceId == null) {
                redisTemplate.opsForStream().acknowledge(GROUP, record);
                return;
            }

            // reading time from the device; messages without it (queued before the upgrade) use the arrival
            long readingMs = readingMillis(dto.get("deviceTimestamp"), envelopeTimestamp);
            String readingTs = String.valueOf(readingMs);
            List<Object> current = redisTemplate.opsForHash().multiGet(hashKey(deviceId),
                    List.of("health_reason", "last_seen", "reading_ts"));
            Long storedReading = toLong(current.get(2));
            // a late redelivery (PEL sweep) must not replace a newer reading
            if (storedReading != null && readingMs < storedReading) {
                log.debug("Telemetria mais antiga que a do hot state, ignorada id={} device={}", record.getId(), deviceId);
                redisTemplate.opsForStream().acknowledge(GROUP, record);
                return;
            }

            Map<String, String> fields = new HashMap<>();
            if (isNewer(envelopeTimestamp, current.get(1))) fields.put("last_seen", envelopeTimestamp);
            fields.put("reading_ts", readingTs);
            Double batteryReading = null;
            Double tempReading = null;

            // TelemetryDTO.readings = Map<String, Float> — extrai lat/lon/bateria se presentes.
            // battery_ts é gravado SEPARADO do last_seen porque nem toda telemetria traz
            // battery_mv (device sem ADC), e o consumidor precisa saber a idade real da leitura.
            Object readings = dto.get("readings");
            if (readings instanceof Map<?, ?> map) {
                Object lat = map.get("latitude");
                Object lon = map.get("longitude");
                Object batteryMv = map.get("battery_mv");
                Object rssi = map.get("rssi");
                Object tempC = map.get("temp_c");
                if (lat != null) fields.put("latitude", String.valueOf(lat));
                if (lon != null) fields.put("longitude", String.valueOf(lon));
                if (batteryMv != null) {
                    batteryReading = toDouble(batteryMv);
                    fields.put("battery_mv", String.valueOf(batteryMv));
                    fields.put("battery_ts", readingTs);
                }
                if (rssi != null) {
                    fields.put("rssi", String.valueOf(rssi));
                    fields.put("rssi_ts", readingTs);
                }
                if (tempC != null) {
                    tempReading = toDouble(tempC);
                    fields.put("temp_c", String.valueOf(tempC));
                    fields.put("temp_ts", readingTs);
                }
            }

            // health so muda (e gera evento) quando o conjunto de motivos muda
            Set<String> previousReasons = parseReasons(current.get(0));
            Double tempLimit = tempReading != null ? deviceTempLimit(deviceId) : null;
            Set<String> reasons = healthEvaluator.evaluate(previousReasons, batteryReading, tempReading, tempLimit);
            boolean healthChanged = !reasons.equals(previousReasons);
            if (healthChanged) {
                fields.put("health", reasons.isEmpty() ? "OK" : "WARNING");
                fields.put("health_reason", String.join(",", reasons));
            }

            redisTemplate.opsForHash().putAll(hashKey(deviceId), fields);
            publishLive(deviceId);

            if (healthChanged) {
                dispatchHealth(deviceId, reasons, batteryReading, tempReading, readingTs, record);
            }
            redisTemplate.opsForStream().acknowledge(GROUP, record);
        } catch (Exception e) {
            log.error("Estado ao vivo não atualizado pela telemetria, nova tentativa em 1 min ({}): {}", record.getId(), e.getMessage(),
                    e instanceof NestedRuntimeException ? null : e);
        }
    }

    // deviceTimestamp is serialized by the agent as epoch seconds with a fraction (or ISO text); null falls back
    static long readingMillis(Object deviceTimestamp, String fallbackMillis) {
        if (deviceTimestamp instanceof Number n) return Math.round(n.doubleValue() * 1000);
        if (deviceTimestamp instanceof String text && !text.isBlank()) {
            try {
                return Instant.parse(text).toEpochMilli();
            } catch (Exception ignored) {
                // falls through to the arrival time
            }
        }
        return parseEpochMillis(fallbackMillis).toEpochMilli();
    }

    private static boolean isNewer(String candidateMillis, Object storedMillis) {
        Long stored = toLong(storedMillis);
        Long candidate = toLong(candidateMillis);
        return stored == null || candidate == null || candidate >= stored;
    }

    private static Long toLong(Object o) {
        if (o == null) return null;
        try {
            return Long.valueOf(String.valueOf(o));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void dispatchHealth(String deviceId, Set<String> reasons, Double batteryMv, Double tempC,
                                String readingMillis, MapRecord<String, String, String> record) {
        Map<String, Object> details = new HashMap<>();
        details.put("health", reasons.isEmpty() ? "OK" : "WARNING");
        details.put("reasons", String.join(",", reasons));
        if (batteryMv != null) details.put("batteryMv", batteryMv);
        if (tempC != null) details.put("tempC", tempC);

        DeviceEvent event = DeviceEvent.builder()
                .eventType(reasons.isEmpty() ? EventType.DEVICE_HEALTH_RECOVERED : EventType.DEVICE_HEALTH_WARNING)
                .deviceId(deviceId)
                .details(details)
                .timestamp(parseEpochMillis(readingMillis))
                .build();

        // prefixo evita colisao com ids do stream:status no dedupe do EventLog
        eventDispatcher.dispatch(event, "telemetry:" + record.getId().getValue());
    }

    private Set<String> parseReasons(Object raw) {
        Set<String> reasons = new TreeSet<>();
        if (raw == null) return reasons;
        for (String r : String.valueOf(raw).split(",")) {
            if (!r.isBlank()) reasons.add(r.trim());
        }
        return reasons;
    }

    private Double toDouble(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        try {
            return Double.valueOf(String.valueOf(o));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Instant parseEpochMillis(String value) {
        try {
            return Instant.ofEpochMilli(Long.parseLong(value));
        } catch (Exception e) {
            return Instant.now();
        }
    }

    // Payload inválido é erro permanente: ACK e descarta.
    // Retorna null quando descartou.
    private Map<String, Object> parseOrDiscard(String payload, MapRecord<String, String, String> record) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> dto = objectMapper.readValue(payload, Map.class);
            return dto;
        } catch (JsonProcessingException e) {
            log.warn("Mensagem ilegível, descartada ({}): {}", record.getId(), e.getMessage());
            redisTemplate.opsForStream().acknowledge(GROUP, record);
            return null;
        }
    }

    private String hashKey(String deviceId) {
        return HASH_PREFIX + deviceId + HASH_SUFFIX;
    }

    // Traduz o estado operacional do firmware pro vocabulário de status do CMDB
    // Written by the govApi from the device's hardware profile; null falls back to the configured limit
    private Double deviceTempLimit(String deviceId) {
        try {
            Object raw = redisTemplate.opsForHash().get(TEMP_HIGH_KEY, deviceId);
            return raw == null ? null : Double.valueOf(raw.toString());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String toCmdbStatus(DeviceState state) {
        return switch (state) {
            case OPERATIONAL, PROVISIONING_SUCCESS, OTA_SUCCESSFUL, BOOT_AUDIT, COMMAND_COMPLETE, FIRMWARE_ROLLBACK -> "ACTIVE";
            case OTA_FOUND, OTA_DOWNLOADING, REBOOTING -> "COMMAND_PENDING";
            case NVS_INIT, WIFI_AP_MODE, WIFI_CONNECTING, TIME_SYNC, PROVISIONING,
                 MQTT_WAITING_CONNECT, MQTT_INIT -> "PROVISIONING";
            case ERROR -> "ERROR";
            case CRITICAL_BATTERY -> "CRITICAL_BATTERY";
            default -> null;
        };
    }

    // Publica o estado completo agregado do device no channel Redis pub/sub.
    // govApi (SseController) assina esse channel e broadcast pros clientes SSE
    private void publishLive(String deviceId) {
        try {
            Map<Object, Object> raw = redisTemplate.opsForHash().entries(hashKey(deviceId));
            if (raw == null || raw.isEmpty()) return;

            Map<String, Object> payload = new HashMap<>();
            payload.put("deviceId", deviceId);
            if (raw.get("last_seen") != null) payload.put("lastSeen", raw.get("last_seen"));
            if (raw.get("status") != null) payload.put("status", raw.get("status"));
            if (raw.get("latitude") != null) payload.put("lat", raw.get("latitude"));
            if (raw.get("longitude") != null) payload.put("lon", raw.get("longitude"));
            if (raw.get("battery_mv") != null) payload.put("batteryMv", raw.get("battery_mv"));
            if (raw.get("battery_ts") != null) payload.put("batteryTs", raw.get("battery_ts"));
            if (raw.get("rssi") != null) payload.put("rssi", raw.get("rssi"));
            if (raw.get("rssi_ts") != null) payload.put("rssiTs", raw.get("rssi_ts"));
            if (raw.get("temp_c") != null) payload.put("tempC", raw.get("temp_c"));
            if (raw.get("temp_ts") != null) payload.put("tempTs", raw.get("temp_ts"));
            if (raw.get("health") != null) payload.put("health", raw.get("health"));
            if (raw.get("health_reason") != null) payload.put("healthReason", raw.get("health_reason"));

            String json = objectMapper.writeValueAsString(payload);
            redisTemplate.convertAndSend(CHANNEL_DEVICE_LIVE, json);
        } catch (Exception e) {
            log.warn("Tempo real: estado do device não publicado: {}", e.getMessage(), e instanceof NestedRuntimeException ? null : e);
        }
    }

    private String strOrNull(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private void ensureGroup(String stream) {
        try {
            redisTemplate.execute((RedisCallback<Object>) connection ->
                connection.execute("XGROUP",
                    "CREATE".getBytes(),
                    stream.getBytes(),
                    GROUP.getBytes(),
                    "$".getBytes(),        // só mensagens novas
                    "MKSTREAM".getBytes()
                )
            );
            log.debug("Consumer group {} criado em {}", GROUP, stream);
        } catch (Exception e) {
            // the reason is in the cause: the outer message is always "Error in execution"
            String msg = String.valueOf(NestedExceptionUtils.getMostSpecificCause(e).getMessage());
            if (msg.contains("BUSYGROUP")) {
                log.debug("Consumer group {} já existe em {}", GROUP, stream);
            } else {
                log.warn("Consumer group {} não criado em {}: {}", GROUP, stream, msg);
            }
        }
    }

    // Recupera mensagens presas no PEL (entregues sem ACK) dos dois streams.
    // Poison messages (> MAX_DELIVERIES) são descartadas com ACK.
    @Scheduled(fixedDelayString = "${app.streams.sweep-interval-ms:60000}", initialDelay = 15000)
    public void sweepPendingMessages() {
        sweepStream(STREAM_STATUS, this::handleStatus);
        sweepStream(STREAM_TELEMETRY, this::handleTelemetry);
    }

    private void sweepStream(String stream,
                             java.util.function.Consumer<MapRecord<String, String, String>> handler) {
        try {
            StreamOperations<String, String, String> ops = redisTemplate.opsForStream();
            PendingMessages pending = ops.pending(stream, GROUP, Range.unbounded(), SWEEP_BATCH);
            if (pending == null || pending.isEmpty()) return;

            List<RecordId> toClaim = new ArrayList<>();
            for (PendingMessage pm : pending) {
                if (pm.getElapsedTimeSinceLastDelivery().compareTo(SWEEP_MIN_IDLE) < 0) continue;
                if (pm.getTotalDeliveryCount() > MAX_DELIVERIES) {
                    log.error("Mensagem descartada depois de {} tentativas ({})", pm.getTotalDeliveryCount(), pm.getId());
                    ops.acknowledge(stream, GROUP, pm.getId());
                    continue;
                }
                toClaim.add(pm.getId());
            }
            if (toClaim.isEmpty()) return;

            List<MapRecord<String, String, String>> claimed = ops.claim(stream, GROUP, consumerName,
                    XClaimOptions.minIdle(SWEEP_MIN_IDLE).ids(toClaim));

            // id pedido mas não retornado = entrada já trimada do stream (MAXLEN) — ACK limpa o PEL
            Set<RecordId> returned = new HashSet<>();
            for (MapRecord<String, String, String> record : claimed) {
                returned.add(record.getId());
            }
            for (RecordId id : toClaim) {
                if (!returned.contains(id)) ops.acknowledge(stream, GROUP, id);
            }

            claimed.forEach(handler);
            if (!claimed.isEmpty()) {
                log.info("{} mensagem(ns) de {} que estavam presas foram reprocessadas", claimed.size(), stream);
            }
        } catch (Exception e) {
            log.warn("Busca por mensagens presas em {} falhou: {}", stream, e.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        if (statusSubscription != null) statusSubscription.cancel();
        if (telemetrySubscription != null) telemetrySubscription.cancel();
        if (container != null) container.stop();
    }
}
