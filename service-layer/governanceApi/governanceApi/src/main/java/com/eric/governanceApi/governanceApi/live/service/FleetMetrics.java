package com.eric.governanceApi.governanceApi.live.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.device.service.DeviceCard;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.live.service.HotStateService.LiveState;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.MultiGauge.Row;
import io.micrometer.core.instrument.Tags;
import lombok.extern.slf4j.Slf4j;

// Devices online and offline, by the same rule of the screens (connection.ts): last signal up to 5 min ago.
// And when each one sent its newest reading, for the alert of a device that went silent
@Component
@Slf4j
public class FleetMetrics {

    private static final Duration ONLINE_MAX = Duration.ofMinutes(5);

    private final Devices devices;
    private final HotStateService hotState;
    private final MultiGauge fleet;
    private final MultiGauge lastReading;

    public FleetMetrics(Devices devices, HotStateService hotState, MeterRegistry registry) {
        this.devices = devices;
        this.hotState = hotState;
        this.fleet = MultiGauge.builder("gov.devices").register(registry);
        this.lastReading = MultiGauge.builder("gov.device.last.reading.seconds").register(registry);
    }

    @Scheduled(fixedDelayString = "${app.metrics.fleet-interval-ms:30000}")
    public void measure() {
        try {
            List<String> ids = devices.idsInService();
            Instant since = Instant.now().minus(ONLINE_MAX);
            Map<String, LiveState> live = hotState.getLiveBulk(ids);
            long online = live.values().stream()
                    .filter(s -> s.lastSeen() != null && !s.lastSeen().isBefore(since)).count();
            fleet.register(List.of(Row.of(Tags.of("state", "online"), online),
                    Row.of(Tags.of("state", "offline"), ids.size() - online)), true);
            Map<String, String> names = devices.cards().stream().filter(c -> c.name() != null)
                    .collect(Collectors.toMap(DeviceCard::deviceId, DeviceCard::name));
            lastReading.register(ids.stream().filter(id -> live.containsKey(id) && live.get(id).readingTs() != null)
                    .map(id -> Row.of(Tags.of("device", id, "name", names.getOrDefault(id, id)), live.get(id).readingTs().getEpochSecond()))
                    .toList(), true);
        } catch (RuntimeException e) {
            // Redis or the database out has its own alert; an empty fleet would look like every device went offline
            log.debug("Devices online não contados: {}", e.getMessage());
            fleet.register(List.of(), true);
            lastReading.register(List.of(), true);
        }
    }
}
