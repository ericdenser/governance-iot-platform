package com.eric.governanceApi.governanceApi.shared.event;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import jakarta.persistence.PostPersist;
import jakarta.persistence.PostRemove;
import jakarta.persistence.PostUpdate;

// On entities that define access (groups, memberships, roles, data clients): any write announces a change
@Component
public class AccessChangeListener {

    private final ApplicationEventPublisher publisher;

    public AccessChangeListener(ApplicationEventPublisher publisher) {
        this.publisher = publisher;
    }

    @PostPersist
    @PostUpdate
    @PostRemove
    public void changed(Object entity) {
        publisher.publishEvent(new AccessChanged(entity.getClass().getSimpleName()));
    }
}
