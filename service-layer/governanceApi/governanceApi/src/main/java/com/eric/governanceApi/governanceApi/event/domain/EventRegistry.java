package com.eric.governanceApi.governanceApi.event.domain;

import java.util.Set;
import jakarta.persistence.PostPersist;
import org.slf4j.event.Level;
import lombok.extern.slf4j.Slf4j;
import com.eric.governanceApi.governanceApi.device.domain.Device;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import lombok.Data;
import lombok.NoArgsConstructor;

@Slf4j
@Entity
@Data
@NoArgsConstructor
public class EventRegistry {
    
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", unique = true, nullable = false, updatable = false)
    private String eventId;

    @Column(name = "event_name")
    private String eventName;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "device_id")
    private Device device;

    @Column(name = "previous_status")
    private String previousStatus;

    @Column(name = "new_status")
    private String newStatus;

    private boolean completed = false;

    @Column(length = 1000)
    private String resultMessage;

    @Column(nullable = false)
    private Instant ocurredAt;

    // Things that went wrong in the device, even when the platform dealt with them
    private static final Set<String> DEVICE_IN_TROUBLE =
        Set.of("DEVICE_CRITICAL_BATTERY", "DEVICE_HEALTH_WARNING", "DEVICE_FIRMWARE_ROLLBACK");

    // One line with how every event ended, the same text the events screen shows
    @PostPersist
    private void logResult() {
        boolean trouble = !completed || DEVICE_IN_TROUBLE.contains(eventName);
        log.atLevel(trouble ? Level.WARN : Level.INFO).log("Evento {}: {}", eventName,
            resultMessage != null ? resultMessage.replaceFirst("(?i)(device) de id \\S+", "$1") : "sem resultado");
    }

    @PrePersist
    private void generateEventID() {
        if (this.eventId == null) {
            this.eventId = UUID.randomUUID().toString();
        }
    }

}
