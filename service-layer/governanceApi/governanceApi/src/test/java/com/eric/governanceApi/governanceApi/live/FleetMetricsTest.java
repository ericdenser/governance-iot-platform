package com.eric.governanceApi.governanceApi.live;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import com.eric.governanceApi.governanceApi.device.service.DeviceCard;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.live.service.FleetMetrics;
import com.eric.governanceApi.governanceApi.live.service.HotStateService;
import com.eric.governanceApi.governanceApi.live.service.HotStateService.LiveState;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

// The number behind the "many devices offline" alert
class FleetMetricsTest {

    private final Devices devices = mock(Devices.class);
    private final HotStateService hotState = mock(HotStateService.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final FleetMetrics metrics = new FleetMetrics(devices, hotState, registry);

    private static LiveState seen(Instant at) {
        return new LiveState(at, null, null, null, null, null, null, null, null, null, null);
    }

    private static LiveState reading(Instant seen, Instant reading) {
        return new LiveState(seen, null, null, null, null, null, null, null, null, null, reading);
    }

    private static DeviceCard card(String id, String name) {
        return new DeviceCard(id, name, "ESP32_S3", "1.0.0", false);
    }

    private double count(String state) {
        return registry.get("gov.devices").tag("state", state).gauge().value();
    }

    @Test
    void onlineIsASignalInTheLastFiveMinutes() {
        when(devices.idsInService()).thenReturn(List.of("now", "old", "never"));
        when(hotState.getLiveBulk(any())).thenReturn(Map.of("now", seen(Instant.now().minusSeconds(200)),
                "old", seen(Instant.now().minusSeconds(400)), "never", LiveState.empty()));
        metrics.measure();
        assertEquals(1, count("online"));
        assertEquals(2, count("offline"));
    }

    // The alert of a silent station reads this: connected (status) and sending readings are different things
    @Test
    void lastReadingIsPublishedPerDeviceEvenWhenItIsStillConnected() {
        Instant reading = Instant.now().minusSeconds(4000);
        when(devices.idsInService()).thenReturn(List.of("st-1", "st-2"));
        when(devices.cards()).thenReturn(List.of(card("st-1", "Estação da sede"), card("st-2", null), card("revoked", "Velha")));
        when(hotState.getLiveBulk(any())).thenReturn(Map.of("st-1", reading(Instant.now(), reading),
                "st-2", reading(Instant.now(), reading)));
        metrics.measure();
        assertEquals(reading.getEpochSecond(), registry.get("gov.device.last.reading.seconds")
                .tags("device", "st-1", "name", "Estação da sede").gauge().value(), 1);
        assertEquals(2, registry.find("gov.device.last.reading.seconds").gauges().size());
        assertEquals("st-2", registry.get("gov.device.last.reading.seconds").tag("device", "st-2").gauge().getId().getTag("name"));
    }

    @Test
    void deviceThatNeverSentAReadingAndDeviceThatLeftHaveNoNumber() {
        when(devices.idsInService()).thenReturn(List.of("new", "leaving"));
        when(hotState.getLiveBulk(any())).thenReturn(Map.of("new", seen(Instant.now()), "leaving", reading(Instant.now(), Instant.now())));
        metrics.measure();
        assertEquals(1, registry.find("gov.device.last.reading.seconds").gauges().size());
        when(devices.idsInService()).thenReturn(List.of("new"));
        when(hotState.getLiveBulk(any())).thenReturn(Map.of("new", seen(Instant.now())));
        metrics.measure();
        assertEquals(0, registry.find("gov.device.last.reading.seconds").gauges().size());
    }

    @Test
    void redisOutIsNotAFleetOffline() {
        when(devices.idsInService()).thenReturn(List.of("now"));
        when(hotState.getLiveBulk(any())).thenReturn(Map.of("now", seen(Instant.now())));
        metrics.measure();
        when(hotState.getLiveBulk(any())).thenThrow(new RedisConnectionFailureException("down"));
        metrics.measure();
        assertNull(registry.find("gov.devices").gauge());
    }
}
