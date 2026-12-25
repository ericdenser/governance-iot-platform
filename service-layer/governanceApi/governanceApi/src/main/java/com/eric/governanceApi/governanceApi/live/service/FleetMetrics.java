package com.eric.governanceApi.governanceApi.live.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.device.service.Devices;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.MultiGauge.Row;
import io.micrometer.core.instrument.Tags;
import lombok.extern.slf4j.Slf4j;

// Devices online and offline, by the same rule of the screens (connection.ts): last signal up to 5 min ago
@Component
@Slf4j
public class FleetMetrics {

    private static final Duration ONLINE_MAX = Duration.ofMinutes(5);

    private final Devices devices;
    private final HotStateService hotState;
    private final MultiGauge fleet;

    public FleetMetrics(Devices devices, HotStateService hotState, MeterRegistry registry) {
        this.devices = devices;
        this.hotState = hotState;
        this.fleet = MultiGauge.builder("gov.devices").register(registry);
    }

    @Scheduled(fixedDelayString = "${app.metrics.fleet-interval-ms:30000}")
    public void measure() {
        try {
            List<String> ids = devices.idsInService();
            Instant since = Instant.now().minus(ONLINE_MAX);
            long online = hotState.getLiveBulk(ids).values().stream()
                    .filter(s -> s.lastSeen() != null && !s.lastSeen().isBefore(since)).count();
            fleet.register(List.of(Row.of(Tags.of("state", "online"), online),
                    Row.of(Tags.of("state", "offline"), ids.size() - online)), true);
        } catch (RuntimeException e) {
            // Redis or the database out has its own alert; an empty fleet would look like every device went offline
            log.debug("Devices online não contados: {}", e.getMessage());
            fleet.register(List.of(), true);
        }
    }
}
