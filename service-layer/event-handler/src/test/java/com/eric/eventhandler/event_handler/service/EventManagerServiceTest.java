package com.eric.eventhandler.event_handler.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

import com.eric.eventhandler.event_handler.enums.DeviceState;
import com.eric.eventhandler.event_handler.enums.EventType;
import com.eric.eventhandler.event_handler.model.dto.StatusDTO;
import com.eric.eventhandler.event_handler.model.entity.DeviceEvent;
import com.eric.eventhandler.event_handler.repository.SnapshotRepository;

// The device's new state is only remembered once its event is safely in the outbox, so a retry still finds the transition
class EventManagerServiceTest {

    @Test
    void transitionIsStillDetectedWhenTheFirstDispatchFailed() {
        SnapshotRepository snapshots = mock(SnapshotRepository.class);
        when(snapshots.findById(anyString())).thenReturn(Optional.empty());
        EventDispatcher dispatcher = mock(EventDispatcher.class);
        doThrow(new DataAccessResourceFailureException("db down")).doNothing().when(dispatcher).dispatch(any(), anyString());
        EventManagerService manager = new EventManagerService(new TransitionDetector(snapshots), dispatcher);
        StatusDTO provisioned = new StatusDTO("d1", "02:00:00:00:00:01", "1.0.0", "", DeviceState.PROVISIONING_SUCCESS,
                null, Instant.now(), null);

        assertThrows(DataAccessResourceFailureException.class, () -> manager.handleStatus(provisioned, "1000-0"));
        manager.handleStatus(provisioned, "1000-0");

        ArgumentCaptor<DeviceEvent> events = ArgumentCaptor.forClass(DeviceEvent.class);
        verify(dispatcher, times(2)).dispatch(events.capture(), anyString());
        assertEquals(List.of(EventType.DEVICE_PROVISIONED, EventType.DEVICE_PROVISIONED),
                events.getAllValues().stream().map(DeviceEvent::getEventType).toList());
    }
}
