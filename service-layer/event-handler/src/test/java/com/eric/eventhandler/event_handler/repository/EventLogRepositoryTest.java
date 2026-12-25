package com.eric.eventhandler.event_handler.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.eric.eventhandler.event_handler.enums.EventDeliveryStatus;
import com.eric.eventhandler.event_handler.enums.EventType;
import com.eric.eventhandler.event_handler.model.entity.EventLog;
import com.eric.eventhandler.event_handler.service.EventQueueMetrics;
import com.eric.eventhandler.event_handler.service.EventRetryScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

// The outbox retry query: oldest undelivered event per device and webhook, including one never tried yet
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class EventLogRepositoryTest {

    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:15-alpine");
    static final String URL = "http://govapi:8082/events/ingest";
    static final List<EventDeliveryStatus> RETRYABLE = List.of(EventDeliveryStatus.FAILED, EventDeliveryStatus.QUEUED);
    static final Instant T0 = Instant.parse("2026-12-15T04:00:00Z");

    static {
        DB.start();
    }

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", DB::getJdbcUrl);
        r.add("spring.datasource.username", DB::getUsername);
        r.add("spring.datasource.password", DB::getPassword);
        r.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    }

    @Autowired
    EventLogRepository repo;

    private EventLog event(EventType type, EventDeliveryStatus status, Instant at, Instant lastAttempt) {
        EventLog e = new EventLog();
        e.setEventType(type);
        e.setDeviceId("d1");
        e.setWebhookUrl(URL);
        e.setPayload("{}");
        e.setDeliveryStatus(status);
        e.setTimestamp(at);
        e.setLastAttemptAt(lastAttempt);
        return repo.save(e);
    }

    private List<EventType> retryable(Instant now) {
        return repo.findRetryable(RETRYABLE, now, PageRequest.of(0, 50)).stream().map(EventLog::getEventType).toList();
    }

    // Queued behind one that failed: once that one is delivered, the queued one (never tried) must come out
    @Test
    void queuedEventIsPickedOnceTheOneAheadIsDelivered() {
        event(EventType.DEVICE_CRITICAL_BATTERY, EventDeliveryStatus.DELIVERED, T0, T0.plusSeconds(300));
        event(EventType.DEVICE_BATTERY_RECOVERED, EventDeliveryStatus.QUEUED, T0.plusSeconds(30), null);

        assertEquals(List.of(EventType.DEVICE_BATTERY_RECOVERED), retryable(T0.plusSeconds(400)));
    }

    @Test
    void queuedEventWaitsWhileTheOneAheadIsNotDelivered() {
        event(EventType.DEVICE_CRITICAL_BATTERY, EventDeliveryStatus.FAILED, T0, T0.plusSeconds(10));
        event(EventType.DEVICE_BATTERY_RECOVERED, EventDeliveryStatus.QUEUED, T0.plusSeconds(30), null);

        assertEquals(List.of(EventType.DEVICE_CRITICAL_BATTERY), retryable(T0.plusSeconds(400)));
    }

    // The service stopped in the middle of a delivery: the status is already in the outbox, so nobody else sends the event
    @Test
    void anEventInterruptedByARestartIsTriedAgain() {
        EventLog interrupted = event(EventType.DEVICE_UPDATED, EventDeliveryStatus.PENDING, Instant.now().minusSeconds(86_400), null);
        interrupted.setWebhookUrl("http://localhost:1/events/ingest");
        repo.saveAndFlush(interrupted);

        new EventRetryScheduler(repo, RestClient.create(), new ObjectMapper().findAndRegisterModules()).redispatch();

        assertEquals(1, repo.findById(interrupted.getId()).orElseThrow().getAttemptCount());
    }

    @Test
    void aDeliveryStillRunningIsNotSentTwice() {
        EventLog running = event(EventType.DEVICE_UPDATED, EventDeliveryStatus.PENDING, Instant.now(), null);

        new EventRetryScheduler(repo, RestClient.create(), new ObjectMapper().findAndRegisterModules()).redispatch();

        assertEquals(EventDeliveryStatus.PENDING, repo.findById(running.getId()).orElseThrow().getDeliveryStatus());
    }

    @Test
    void theQueueSaysHowLongTheOldestEventWaits() {
        var registry = new SimpleMeterRegistry();
        new EventQueueMetrics(repo, registry);
        assertEquals(0, registry.get("gov.events.oldest.seconds").gauge().value());

        event(EventType.DEVICE_UPDATED, EventDeliveryStatus.DELIVERED, Instant.now().minusSeconds(9000), null);
        event(EventType.DEVICE_UPDATED, EventDeliveryStatus.FAILED, Instant.now().minusSeconds(900), null);
        event(EventType.DEVICE_UPDATED, EventDeliveryStatus.QUEUED, Instant.now().minusSeconds(30), null);

        assertEquals(2, registry.get("gov.events.waiting").gauge().value());
        assertEquals(900, registry.get("gov.events.oldest.seconds").gauge().value(), 5);
    }
}
