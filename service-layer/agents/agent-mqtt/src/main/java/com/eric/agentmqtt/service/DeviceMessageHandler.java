package com.eric.agentmqtt.service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.eric.agent.proto.DeviceError;
import com.eric.agent.proto.DeviceStatus;
import com.eric.agent.proto.DeviceTelemetry;
import com.eric.agent.proto.SensorReading;
import com.eric.agentmqtt.model.ErrorDTO;
import com.eric.agentmqtt.model.StatusDTO;
import com.eric.agentmqtt.model.TelemetryDTO;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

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

    public void handle(String topic, byte[] payload) {
        String deviceId = topic.substring(topic.indexOf("/") + 1);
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
                log.info("{}", dto);
                statusForwardingService.fowardStatusToEventHandler(dto);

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
                log.info("{}", dto);
                errorForwardingService.fowardErrorToEventHandler(dto);

            } else if (topic.startsWith("telemetry/")) {
                DeviceTelemetry proto = DeviceTelemetry.parseFrom(payload);
                if (claimsAnotherDevice(topic, deviceId, proto.getDeviceId())) return;
                Map<String, Float> readings = new LinkedHashMap<>();
                for (SensorReading r : proto.getReadingsList()) {
                    readings.put(r.getKey(), r.getValue());
                }
                long ms = proto.getTimestampMs() > 0 ? proto.getTimestampMs() : proto.getTimestamp() * 1000;
                Instant measured = readingTime(ms);
                TelemetryDTO dto = measured != null
                    ? new TelemetryDTO(deviceId, readings, measured, "device")
                    // no clock on the device: arrival time, minus how long the reading waited in its buffer
                    : new TelemetryDTO(deviceId, readings, Instant.now().minusMillis(proto.getAgeMs()), "server");
                log.info("{}", dto);
                telemetryForwardingService.forwardTelemetryToDataLogger(dto);
            }
        } catch (StreamPublishException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Falha ao decodificar payload protobuf (tópico={}): {}", topic, e.getMessage());
        }
    }

    // A device may only speak for itself: a payload naming another device is dropped
    private static boolean claimsAnotherDevice(String topic, String topicDevice, String payloadDevice) {
        if (payloadDevice == null || payloadDevice.isBlank() || payloadDevice.equals(topicDevice)) return false;
        log.warn("Mensagem descartada: tópico {} traz device_id {} no payload", topic, payloadDevice);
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
