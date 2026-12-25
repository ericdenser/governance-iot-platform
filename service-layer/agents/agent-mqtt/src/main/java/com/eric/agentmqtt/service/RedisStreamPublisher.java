package com.eric.agentmqtt.service;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.MDC;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

// Producer central de mensagens em Redis Streams.
@Service
@Slf4j
public class RedisStreamPublisher {

    public static final String STREAM_STATUS = "stream:status";
    public static final String STREAM_TELEMETRY = "stream:telemetry";
    public static final String STREAM_ERROR = "stream:error";

    // Memory backstop only (~270 MB of telemetry); StreamTrimmer removes what was consumed
    public static final long MAX_ENTRIES = 1_000_000L;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;


    public RedisStreamPublisher(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public RecordId publish(String stream, String deviceId, String type, Object payload) {
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            log.error("Falha ao serializar payload pra stream {}: {}", stream, e.getMessage());
            return null;
        }

        Map<String, String> envelope = new LinkedHashMap<>();
        envelope.put("deviceId", deviceId == null ? "" : deviceId);
        envelope.put("timestamp", String.valueOf(System.currentTimeMillis()));
        envelope.put("type", type);
        envelope.put("payload", payloadJson);
        // consumers log the same id
        String trace = MDC.get("trace");
        if (trace != null) envelope.put("trace", trace);

        MapRecord<String, String, String> record = StreamRecords
                .mapBacked(envelope)
                .withStreamKey(stream);

        try {
            XAddOptions options = XAddOptions.maxlen(MAX_ENTRIES).approximateTrimming(true);
            RecordId id = redisTemplate.opsForStream().add(record, options);
            log.debug("XADD {} id={} device={}", stream, id, deviceId);
            return id;
        } catch (Exception e) {
            log.error("Redis não aceitou a mensagem em {}; o broker vai entregar de novo: {}", stream, e.getMessage());
            throw new StreamPublishException(stream, e);
        }
    }
}
