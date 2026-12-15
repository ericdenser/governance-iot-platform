package com.eric.eventhandler.event_handler.service;

import org.springframework.stereotype.Service;

import com.eric.eventhandler.event_handler.model.dto.StatusDTO;
import com.eric.eventhandler.event_handler.model.entity.DeviceEvent;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class EventManagerService {
    


    private final TransitionDetector detector;
    private final EventDispatcher dispatcher;

    public EventManagerService(TransitionDetector detector, EventDispatcher dispatcher) {
        this.dispatcher = dispatcher;
        this.detector = detector;
    }

    public void handleStatus(StatusDTO statusDto, String messageId) {
            // log.info("Status recebido: Device = {} MAC={} status={} fw=v{} params={} activeSensors={}",
            //   statusDto.deviceId(), statusDto.mac(), statusDto.status(), statusDto.firmwareVersion(), statusDto.params(), statusDto.activeSensors());

        // the container thread and the PEL sweep may handle the same device at once: one at a time avoids duplicate events
        synchronized (detector) {
            DeviceEvent event = detector.detect(statusDto);
            // a failure here propagates before the state is remembered, so the retry finds the same transition
            if (event != null) dispatcher.dispatch(event, messageId);
            detector.remember(statusDto);
        }
    }

    // Status already turned into an event earlier (its dispatch worked, remembering the state did not)
    public void remember(StatusDTO statusDto) {
        synchronized (detector) {
            detector.remember(statusDto);
        }
    }
}
