package com.eric.eventhandler.event_handler.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServiceUnavailable;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.eric.eventhandler.event_handler.config.AppConfig;
import com.eric.eventhandler.event_handler.enums.EventDeliveryStatus;
import com.eric.eventhandler.event_handler.enums.EventType;
import com.eric.eventhandler.event_handler.model.entity.DeviceEvent;
import com.eric.eventhandler.event_handler.model.entity.EventLog;
import com.eric.eventhandler.event_handler.repository.EventLogRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

// A govApi outage, however long, must not make the event-handler give up on an event
class EventRetrySchedulerTest {

    static final String URL = "http://govapi:8082/events/ingest";
    final ObjectMapper mapper = new AppConfig().objectMapper();
    final EventLogRepository repo = mock(EventLogRepository.class);
    MockRestServiceServer govapi;
    EventRetryScheduler scheduler;
    EventLog entry;

    @BeforeEach
    void setUp() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        govapi = MockRestServiceServer.bindTo(builder).build();
        scheduler = new EventRetryScheduler(repo, builder.build(), mapper);
        entry = new EventLog();
        entry.setEventType(EventType.DEVICE_PROVISIONED);
        entry.setDeviceId("d1");
        entry.setWebhookUrl(URL);
        entry.setPayload(mapper.writeValueAsString(DeviceEvent.builder()
                .eventType(EventType.DEVICE_PROVISIONED).deviceId("d1").timestamp(Instant.now()).build()));
        entry.setDeliveryStatus(EventDeliveryStatus.FAILED);
        entry.setAttemptCount(7);
        when(repo.findRetryable(any(), any(), any())).thenReturn(List.of(entry));
    }

    // The outbox only works if what it stored can be read back
    @Test
    void storedPayloadIsReadBack() throws Exception {
        mapper.readValue(entry.getPayload(), DeviceEvent.class);
    }

    @Test
    void govApiDownKeepsTheEventForTheNextTry() {
        govapi.expect(requestTo(URL)).andRespond(withException(new IOException("connection refused")));
        scheduler.redispatch();
        assertEquals(EventDeliveryStatus.FAILED, entry.getDeliveryStatus());
    }

    @Test
    void govApiErrorKeepsTheEventForTheNextTry() {
        govapi.expect(requestTo(URL)).andRespond(withServiceUnavailable());
        scheduler.redispatch();
        assertEquals(EventDeliveryStatus.FAILED, entry.getDeliveryStatus());
    }

    // 4xx: the govApi refuses the event itself, trying again will not change that
    @Test
    void refusedEventIsAbandoned() {
        govapi.expect(requestTo(URL)).andRespond(withBadRequest());
        scheduler.redispatch();
        assertEquals(EventDeliveryStatus.ABANDONED, entry.getDeliveryStatus());
    }

    @Test
    void afterManyFailuresItIsTriedAgainWithinFiveMinutes() {
        entry.setLastAttemptAt(Instant.now().minusSeconds(5 * 60 + 1));
        govapi.expect(requestTo(URL)).andRespond(withServiceUnavailable());
        scheduler.redispatch();
        govapi.verify();
    }

    // Hours later the govApi still logs the event with the id of the device message
    @Test
    void aLaterAttemptCarriesTheIdOfTheMessage() {
        entry.setTrace("a1b2c3d4e5f6");
        RestClient.Builder builder = AppConfig.traced(RestClient.builder());
        govapi = MockRestServiceServer.bindTo(builder).build();
        govapi.expect(requestTo(URL)).andExpect(header("X-Request-Id", "a1b2c3d4e5f6")).andRespond(withSuccess());
        new EventRetryScheduler(repo, builder.build(), mapper).redispatch();
        govapi.verify();
        assertEquals(EventDeliveryStatus.DELIVERED, entry.getDeliveryStatus());
    }
}
