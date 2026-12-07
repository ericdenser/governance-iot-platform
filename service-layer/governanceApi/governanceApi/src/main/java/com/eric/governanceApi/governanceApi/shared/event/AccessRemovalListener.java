package com.eric.governanceApi.governanceApi.shared.event;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostRemove;
import jakarta.persistence.PostUpdate;

// On devices: deletion, and changes of name/chip/firmware; status updates happen all the time and change no access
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

    @PostLoad
    @PostPersist
    public void remember(Object entity) {
        if (entity instanceof AccessFingerprinted f) f.rememberAccessFingerprint();
    }

    // Rename, chip or firmware change reach the projection now; status and telemetry writes do not
    @PostUpdate
    public void updated(Object entity) {
        if (entity instanceof AccessFingerprinted f && f.accessFingerprintChanged()) {
            publisher.publishEvent(new AccessChanged(entity.getClass().getSimpleName() + " renamed or updated"));
            f.rememberAccessFingerprint();
        }
    }
}
