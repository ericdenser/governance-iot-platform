package com.eric.governanceApi.governanceApi.event;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.event.domain.EventType;
import com.eric.governanceApi.governanceApi.event.dto.DeviceEventWebhookDTO;
import com.eric.governanceApi.governanceApi.event.service.EventDispatcherService;
import com.eric.governanceApi.governanceApi.event.handler.DeviceEventHandler;
import com.eric.governanceApi.governanceApi.support.Events;

class EventDispatcherServiceTest {

    private static DeviceEventHandler handlerFor(EventType type) {
        DeviceEventHandler handler = mock(DeviceEventHandler.class);
        when(handler.handles()).thenReturn(type);
        return handler;
    }

    private final DeviceEventHandler updated = handlerFor(EventType.DEVICE_UPDATED);
    private final DeviceEventHandler provisioned = handlerFor(EventType.DEVICE_PROVISIONED);
    private final EventDispatcherService dispatcher = new EventDispatcherService(List.of(updated, provisioned));

    @Test
    void sendsTheEventToTheHandlerOfItsType() {
        DeviceEventWebhookDTO event = Events.of("DEVICE_UPDATED", "dev-1");

        dispatcher.dispatch(event);

        verify(updated).process(event);
        verify(provisioned, never()).process(any());
    }

    @Test
    void dropsUnknownAndMissingTypesWithoutFailing() {
        dispatcher.dispatch(Events.of("NOT_AN_EVENT", "dev-1"));
        dispatcher.dispatch(Events.of(null, "dev-1"));

        verify(updated, never()).process(any());
    }

    @Test
    void dropsATypeNobodyHandles() {
        dispatcher.dispatch(Events.of("DEVICE_OFFLINE", "dev-1"));

        verify(updated, never()).process(any());
        verify(provisioned, never()).process(any());
    }
}
