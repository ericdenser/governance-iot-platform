package com.eric.governanceApi.governanceApi.shared.event;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import jakarta.persistence.PostRemove;

// On devices: only deletion matters here, status updates happen all the time and change no access
@Component
public class AccessRemovalListener {

    private final ApplicationEventPublisher publisher;

    public AccessRemovalListener(ApplicationEventPublisher publisher) {
        this.publisher = publisher;
    }

    @PostRemove
    public void removed(Object entity) {
        publisher.publishEvent(new AccessChanged(entity.getClass().getSimpleName() + " removed"));
    }
}
