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
        return new LiveState(at, null, null, null, null, null, null, null, null, null);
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
