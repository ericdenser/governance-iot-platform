package com.eric.agentmqtt.service;

import org.slf4j.event.Level;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.eric.agent.proto.DeviceError;
import com.eric.agent.proto.DeviceStatus;
import com.eric.agent.proto.DeviceTelemetry;
import com.eric.agent.proto.SensorReading;
import com.eric.agentmqtt.config.RequestTrace;
import com.eric.agentmqtt.model.ErrorDTO;
import com.eric.agentmqtt.model.StatusDTO;
import com.eric.agentmqtt.model.TelemetryDTO;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.Metrics;
import lombok.extern.slf4j.Slf4j;
import com.google.protobuf.InvalidProtocolBufferException;

// Decodes one device message and forwards it; the device is the one in the topic (the broker ACL vouches for it)
@Slf4j
@Service
public class DeviceMessageHandler {

    // Device sem RTC/GPS/NTP manda epoch desde o boot (1970); usa a hora de recebimento
    private static final Instant MIN_DEVICE_TIME = Instant.parse("2024-01-01T00:00:00Z");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final StatusForwardingService statusForwardingService;
    private final ErrorForwardingService errorForwardingService;
    private final TelemetryForwardingService telemetryForwardingService;

    public DeviceMessageHandler(StatusForwardingService statusForwardingService,
                                ErrorForwardingService errorForwardingService,
                                TelemetryForwardingService telemetryForwardingService) {
        this.statusForwardingService = statusForwardingService;
        this.errorForwardingService = errorForwardingService;
        this.telemetryForwardingService = telemetryForwardingService;
    }

    private final AtomicLong statuses = new AtomicLong();
    private final AtomicLong readings = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private final AtomicLong repeated = new AtomicLong();
    private final AtomicLong discarded = new AtomicLong();
    private boolean idle = false;

    // One line a minute instead of one per message; when everything stops it says so once
    @Scheduled(fixedRate = 60_000, initialDelay = 60_000)
    void summary() {
        long s = statuses.getAndSet(0), t = readings.getAndSet(0), e = errors.getAndSet(0);
        long r = repeated.getAndSet(0), d = discarded.getAndSet(0);
        count("telemetry", t);
        count("status", s);
        count("error", e);
        count("repeated", r);
        count("discarded", d);
        boolean quiet = s + t + e + r + d == 0;
        if (quiet && !idle) log.info("Nenhuma mensagem de device no último minuto");
        if (!quiet) log.atLevel(d > 0 ? Level.WARN : Level.INFO)
            .log("Último minuto: {} telemetrias, {} status, {} erros, {} repetidas, {} descartadas", t, s, e, r, d);
        idle = quiet;
    }

    private static void count(String kind, long amount) {
        Metrics.counter("gov.messages", "kind", kind).increment(amount);
    }

    public void handle(String topic, byte[] payload) {
        String deviceId = topic.substring(topic.indexOf("/") + 1);
        // the id is born here and follows the message through the stream to every consumer
        MDC.put(RequestTrace.KEY, RequestTrace.newId());
        MDC.put("device", deviceId);
        try {
            forward(topic, deviceId, payload);
        } finally {
            MDC.clear();
        }
    }

    private void forward(String topic, String deviceId, byte[] payload) {
        try {
            if (topic.startsWith("status/")) {
                DeviceStatus proto = DeviceStatus.parseFrom(payload);
                StatusDTO dto = new StatusDTO(
                    deviceId,
                    proto.getMac(),
                    proto.getFwVersion(),
                    proto.getSsid(),
                    String.valueOf(proto.getState()),
                    parseDetail(proto.getDetail()),
                    deviceTime(proto.getTimestamp()),
                    proto.getActiveSensors()
                );
                log.debug("{}", dto);
                statusForwardingService.fowardStatusToEventHandler(dto);
                statuses.incrementAndGet();

            } else if (topic.startsWith("error/")) {
                DeviceError err = DeviceError.parseFrom(payload);
                if (claimsAnotherDevice(topic, deviceId, err.getDeviceId())) return;
                ErrorDTO dto = new ErrorDTO(
                    deviceId,
                    err.getMac(),
                    err.getFwVersion(),
                    err.getSsid(),
                    String.valueOf(err.getErrorCode()),
                    err.getErrorMsg(),
                    err.getErrorSource(),
                    err.getExtra().isEmpty() ? null : err.getExtra(),
                    err.getResolved(),
                    deviceTime(err.getTimestamp())
                );
                log.info("Erro {}: código {}, {}", err.getResolved() ? "resolvido no device" : "recebido do device", dto.errorCode(), dto.errorMsg());
                errorForwardingService.fowardErrorToEventHandler(dto);
                errors.incrementAndGet();

            } else if (topic.startsWith("telemetry/")) {
                DeviceTelemetry proto = DeviceTelemetry.parseFrom(payload);
                if (claimsAnotherDevice(topic, deviceId, proto.getDeviceId())) return;
                Map<String, Float> values = new LinkedHashMap<>();
                for (SensorReading r : proto.getReadingsList()) {
                    values.put(r.getKey(), r.getValue());
                }
                long ms = proto.getTimestampMs() > 0 ? proto.getTimestampMs() : proto.getTimestamp() * 1000;
                Instant measured = readingTime(ms);
                TelemetryDTO dto = measured != null
                    ? new TelemetryDTO(deviceId, values, measured, "device")
                    // no clock on the device: arrival time, minus how long the reading waited in its buffer
                    : new TelemetryDTO(deviceId, values, Instant.now().minusMillis(proto.getAgeMs()), "server");
                // resent because its PUBACK was lost: already in the stream
                if (measured != null && alreadyForwarded(deviceId, ms)) {
                    repeated.incrementAndGet();
                    log.debug("Telemetria repetida descartada device={} ts={}", deviceId, ms);
                    return;
                }
                log.debug("{}", dto);
                telemetryForwardingService.forwardTelemetryToDataLogger(dto);
                readings.incrementAndGet();
                // only after XADD worked, so the broker's redelivery of a failed one still goes through
                if (measured != null) remember(deviceId, ms);
            }
        } catch (StreamPublishException e) {
            throw e;
        } catch (InvalidProtocolBufferException e) {
            discarded.incrementAndGet();
            log.warn("Mensagem ilegível em {}, descartada: {}", topic, e.getMessage());
        } catch (Exception e) {
            // unexpected (a bug), not the device's fault
            discarded.incrementAndGet();
            log.error("Falha ao tratar a mensagem de {}, descartada", topic, e);
        }
    }

    // Device time of the last readings forwarded per device; a resend arrives within seconds
    private static final int RECENT_PER_DEVICE = 32;
    private final Map<String, Deque<Long>> recent = new ConcurrentHashMap<>();

    private boolean alreadyForwarded(String deviceId, long ms) {
        Deque<Long> times = recent.get(deviceId);
        return times != null && times.contains(ms);
    }

    private void remember(String deviceId, long ms) {
        Deque<Long> times = recent.computeIfAbsent(deviceId, k -> new ArrayDeque<>());
        times.addLast(ms);
        if (times.size() > RECENT_PER_DEVICE) times.removeFirst();
    }

    // A device may only speak for itself: a payload naming another device is dropped
    private boolean claimsAnotherDevice(String topic, String topicDevice, String payloadDevice) {
        if (payloadDevice == null || payloadDevice.isBlank() || payloadDevice.equals(topicDevice)) return false;
        discarded.incrementAndGet();
        log.warn("Mensagem descartada: chegou em {} dizendo ser do device {}", topic, payloadDevice);
        return true;
    }

    // A clock more than this ahead of the server is not set right
    private static final Duration MAX_AHEAD = Duration.ofHours(1);

    // Reading time from the firmware, or null when the device has no valid clock (never set, or far ahead)
    static Instant readingTime(long epochMs) {
        if (epochMs <= 0) return null;
        Instant ts = Instant.ofEpochMilli(epochMs);
        if (ts.isBefore(MIN_DEVICE_TIME) || ts.isAfter(Instant.now().plus(MAX_AHEAD))) return null;
        return ts;
    }

    private static Instant deviceTime(long epochSeconds) {
        Instant now = Instant.now();
        if (epochSeconds <= 0) return now;
        Instant ts = Instant.ofEpochSecond(epochSeconds);
        if (ts.isBefore(MIN_DEVICE_TIME) || ts.isAfter(now.plus(Duration.ofDays(1)))) return now;
        return ts;
    }

    private static Map<String, Object> parseDetail(String detail) {
        if (detail == null || detail.isBlank()) return null;
        try {
            return MAPPER.readValue(detail, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of("detail", detail);
        }
    }
}
