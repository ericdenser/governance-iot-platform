package com.eric.eventhandler.event_handler.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Arrays;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

// A status redelivered late by the PEL sweep must not bring back an old status or an old last_seen
@ExtendWith(OutputCaptureExtension.class)
class HotStateStatusTest {

    static final Instant SENT = Instant.parse("2026-12-14T12:40:00Z");
    static final Instant ARRIVED = Instant.parse("2026-12-14T12:40:01Z");

    final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    final HashOperations<String, Object, Object> hash = mock(HashOperations.class);
    @SuppressWarnings("unchecked")
    final StreamOperations<String, Object, Object> stream = mock(StreamOperations.class);
    HotStateProjector projector;

    @BeforeEach
    void setUp() {
        when(redis.opsForHash()).thenReturn(hash);
        when(redis.opsForStream()).thenReturn(stream);
        projector = new HotStateProjector(mock(RedisConnectionFactory.class), redis, new ObjectMapper(),
                mock(HealthEvaluator.class), mock(EventDispatcher.class), "0");
    }

    private void stored(Instant lastSeen, Instant statusTs) {
        when(hash.multiGet(eq("device:d1:last"), anyCollection())).thenReturn(Arrays.asList(
                lastSeen == null ? null : String.valueOf(lastSeen.toEpochMilli()),
                statusTs == null ? null : String.valueOf(statusTs.toEpochMilli())));
    }

    // state 15 = ERROR, 8 = OPERATIONAL
    private static MapRecord<String, String, String> status(int state, Instant sent, Instant arrived) {
        return StreamRecords.newRecord().in("stream:status").withId(RecordId.of(arrived.toEpochMilli() + "-0"))
            .ofMap(Map.of("deviceId", "d1", "timestamp", String.valueOf(arrived.toEpochMilli()), "type", "STATUS",
                "payload", "{\"deviceId\":\"d1\",\"status\":\"" + state + "\",\"deviceTimestamp\":" + sent.getEpochSecond() + ".000000000}"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> written() {
        ArgumentCaptor<Map<String, String>> m = ArgumentCaptor.forClass(Map.class);
        verify(hash).putAll(eq("device:d1:last"), m.capture());
        return m.getValue();
    }

    @Test
    void newStatusIsWrittenWithItsTime() {
        stored(null, null);
        projector.handleStatus(status(8, SENT, ARRIVED));
        Map<String, String> w = written();
        assertEquals("ACTIVE", w.get("status"));
        assertEquals(String.valueOf(SENT.toEpochMilli()), w.get("status_ts"));
        assertEquals(String.valueOf(ARRIVED.toEpochMilli()), w.get("last_seen"));
    }

    @Test
    void olderStatusDoesNotReplaceANewerOne() {
        stored(ARRIVED.plusSeconds(120), SENT.plusSeconds(120));
        projector.handleStatus(status(15, SENT, ARRIVED));
        verify(hash, never()).putAll(anyString(), any());
        verify(stream).acknowledge(eq("hotstate-group"), any(MapRecord.class));
    }

    // A bug needs the line of code; a known outage needs only the sentence
    @Test
    void onlyAnUnexpectedErrorCarriesAStackTrace(CapturedOutput out) {
        when(hash.multiGet(anyString(), anyCollection())).thenThrow(new RedisConnectionFailureException("redis down"));
        projector.handleStatus(status(8, SENT, ARRIVED));
        assertTrue(out.getOut().contains("redis down"), out.getOut());
        assertFalse(out.getOut().contains("\tat "), out.getOut());

        when(redis.opsForHash()).thenThrow(new IllegalArgumentException("a bug"));
        projector.handleStatus(status(8, SENT, ARRIVED));
        assertTrue(out.getOut().contains("IllegalArgumentException: a bug"), out.getOut());
        assertTrue(out.getOut().contains("\tat "), out.getOut());
    }

    @Test
    void lastSeenNeverGoesBack() {
        stored(ARRIVED.plusSeconds(120), null);
        projector.handleStatus(status(8, SENT, ARRIVED));
        assertFalse(written().containsKey("last_seen"));
    }
}
