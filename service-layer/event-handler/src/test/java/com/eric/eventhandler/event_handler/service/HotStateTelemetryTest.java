package com.eric.eventhandler.event_handler.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.eric.eventhandler.event_handler.model.entity.DeviceEvent;
import com.fasterxml.jackson.databind.ObjectMapper;

// Hot state keeps the reading time from the device and never goes back in time on a late redelivery
class HotStateTelemetryTest {

    static final Instant MEASURED = Instant.parse("2026-12-14T12:40:00Z");
    static final Instant ARRIVED = Instant.parse("2026-12-14T13:00:00Z");

    final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    final HashOperations<String, Object, Object> hash = mock(HashOperations.class);
    @SuppressWarnings("unchecked")
    final StreamOperations<String, Object, Object> stream = mock(StreamOperations.class);
    final HealthEvaluator health = mock(HealthEvaluator.class);
    final EventDispatcher dispatcher = mock(EventDispatcher.class);
    HotStateProjector projector;

    @BeforeEach
    void setUp() {
        when(redis.opsForHash()).thenReturn(hash);
        when(redis.opsForStream()).thenReturn(stream);
        when(hash.entries(anyString())).thenReturn(Map.of("last_seen", "1"));
        when(health.evaluate(any(), any(), any(), any())).thenReturn(Set.of());
        projector = new HotStateProjector(mock(RedisConnectionFactory.class), redis, new ObjectMapper(), health, dispatcher, "0");
    }

    private void stored(String lastSeen, String readingTs, String reasons) {
        when(hash.multiGet(eq("device:d1:last"), anyCollection())).thenReturn(Arrays.asList(reasons, lastSeen, readingTs));
    }

    private static MapRecord<String, String, String> record(Instant measured, Instant arrived) {
        String ts = measured == null ? "" : ",\"deviceTimestamp\":" + measured.getEpochSecond() + ".000000000";
        return StreamRecords.newRecord().in("stream:telemetry").withId(RecordId.of(arrived.toEpochMilli() + "-0"))
            .ofMap(Map.of("deviceId", "d1", "timestamp", String.valueOf(arrived.toEpochMilli()), "type", "TELEMETRY",
                "payload", "{\"deviceId\":\"d1\",\"readings\":{\"battery_mv\":3300.0,\"temp_c\":80.0}" + ts + "}"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> written() {
        ArgumentCaptor<Map<String, String>> m = ArgumentCaptor.forClass(Map.class);
        verify(hash).putAll(eq("device:d1:last"), m.capture());
        return m.getValue();
    }

    @Test
    void readingTimesComeFromTheDeviceAndLastSeenIsTheArrival() {
        stored(null, null, null);
        projector.handleTelemetry(record(MEASURED, ARRIVED));
        Map<String, String> w = written();
        assertEquals(String.valueOf(MEASURED.toEpochMilli()), w.get("battery_ts"));
        assertEquals(String.valueOf(MEASURED.toEpochMilli()), w.get("temp_ts"));
        assertEquals(String.valueOf(ARRIVED.toEpochMilli()), w.get("last_seen"));
    }

    @Test
    void healthEventCarriesTheReadingTime() {
        stored(null, null, null);
        when(health.evaluate(any(), any(), any(), any())).thenReturn(Set.of(HealthEvaluator.HIGH_TEMP));
        projector.handleTelemetry(record(MEASURED, ARRIVED));
        ArgumentCaptor<DeviceEvent> e = ArgumentCaptor.forClass(DeviceEvent.class);
        verify(dispatcher).dispatch(e.capture(), anyString());
        assertEquals(MEASURED, e.getValue().getTimestamp());
    }

    // A message the sweep redelivers late must not overwrite a newer reading
    @Test
    void olderReadingDoesNotOverwriteANewerOne() {
        stored(String.valueOf(ARRIVED.plusSeconds(60).toEpochMilli()), String.valueOf(MEASURED.plusSeconds(600).toEpochMilli()), null);
        projector.handleTelemetry(record(MEASURED, ARRIVED));
        verify(hash, never()).putAll(anyString(), any());
        verify(dispatcher, never()).dispatch(any(), anyString());
        verify(stream).acknowledge(eq("hotstate-group"), any(MapRecord.class));
    }

    // Messages queued before the upgrade carry no device time: the arrival stands in, as before
    @Test
    void messageWithoutDeviceTimeUsesTheArrival() {
        stored(null, null, null);
        projector.handleTelemetry(record(null, ARRIVED));
        assertEquals(String.valueOf(ARRIVED.toEpochMilli()), written().get("battery_ts"));
    }

    @Test
    void lastSeenNeverGoesBack() {
        stored(String.valueOf(ARRIVED.plusSeconds(60).toEpochMilli()), null, null);
        projector.handleTelemetry(record(MEASURED, ARRIVED));
        assertFalse(written().containsKey("last_seen"));
    }
}
