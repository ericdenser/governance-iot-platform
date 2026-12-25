package com.eric.eventhandler.event_handler.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Component;

import com.eric.eventhandler.event_handler.enums.EventDeliveryStatus;
import com.eric.eventhandler.event_handler.repository.EventLogRepository;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

// Events the govApi has not received yet: how many, and for how long the oldest one waits
@Component
public class EventQueueMetrics {

    private static final List<EventDeliveryStatus> WAITING =
        List.of(EventDeliveryStatus.PENDING, EventDeliveryStatus.QUEUED, EventDeliveryStatus.FAILED);

    public EventQueueMetrics(EventLogRepository repo, MeterRegistry registry) {
        Gauge.builder("gov.events.waiting", repo, r -> r.countByDeliveryStatusIn(WAITING)).register(registry);
        Gauge.builder("gov.events.oldest.seconds", repo, EventQueueMetrics::oldestSeconds).register(registry);
    }

    private static double oldestSeconds(EventLogRepository repo) {
        Instant oldest = repo.oldestIn(WAITING);
        return oldest == null ? 0 : Math.max(0, Duration.between(oldest, Instant.now()).toSeconds());
    }
}
