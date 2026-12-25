package com.eric.agentmqtt.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

class RedisStreamPublisherTest {

    @Test
    @SuppressWarnings("unchecked")
    void failedXaddThrows() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> ops = mock(StreamOperations.class);
        when(redis.opsForStream()).thenReturn(ops);
        when(ops.add(any(MapRecord.class), any(XAddOptions.class)))
            .thenThrow(new RedisConnectionFailureException("down"));

        RedisStreamPublisher publisher = new RedisStreamPublisher(redis, new ObjectMapper());
        assertThrows(StreamPublishException.class,
            () -> publisher.publish(RedisStreamPublisher.STREAM_TELEMETRY, "d1", "TELEMETRY", Map.of("a", 1)));
    }

    // Consumers log the id under which the agent received the message
    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void theIdOfTheMessageGoesIntoTheStream() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> ops = mock(StreamOperations.class);
        when(redis.opsForStream()).thenReturn(ops);
        MDC.put("trace", "a1b2c3d4e5f6");
        try {
            new RedisStreamPublisher(redis, new ObjectMapper()).publish(RedisStreamPublisher.STREAM_ERROR, "d1", "ERROR", Map.of("a", 1));
        } finally {
            MDC.clear();
        }
        ArgumentCaptor<MapRecord> sent = ArgumentCaptor.forClass(MapRecord.class);
        verify(ops).add(sent.capture(), any(XAddOptions.class));
        assertEquals("a1b2c3d4e5f6", ((Map<String, String>) sent.getValue().getValue()).get("trace"));
    }
}
