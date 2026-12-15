package com.eric.agentmqtt.service;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.jupiter.api.Test;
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
}
