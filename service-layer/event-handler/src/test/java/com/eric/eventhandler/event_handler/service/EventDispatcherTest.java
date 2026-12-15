package com.eric.eventhandler.event_handler.service;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.eric.eventhandler.event_handler.config.AppConfig;
import com.eric.eventhandler.event_handler.enums.EventType;
import com.eric.eventhandler.event_handler.model.entity.DeviceEvent;
import com.eric.eventhandler.event_handler.repository.EventLogRepository;

// The outbox row must exist before the status is acknowledged: without the database the status is not consumed
class EventDispatcherTest {

    @Test
    void databaseDownFailsTheDispatchInsteadOfLosingTheEvent() {
        SubscriberRegistry registry = mock(SubscriberRegistry.class);
        when(registry.getWebhooksFor(EventType.DEVICE_PROVISIONED)).thenReturn(Set.of("http://govapi:8082/events/ingest"));
        EventLogRepository repo = mock(EventLogRepository.class);
        when(repo.existsByDeviceIdAndWebhookUrlAndDeliveryStatusIn(anyString(), anyString(), anyList())).thenReturn(false);
        when(repo.save(any())).thenThrow(new DataAccessResourceFailureException("db down"));
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer.bindTo(builder).build();
        EventDispatcher dispatcher = new EventDispatcher(registry, repo, builder.build(), new AppConfig().objectMapper());

        assertThrows(DataAccessException.class, () -> dispatcher.dispatch(DeviceEvent.builder()
                .eventType(EventType.DEVICE_PROVISIONED).deviceId("d1").timestamp(Instant.now()).build(), "1000-0"));
    }
}
