package com.eric.governanceApi.governanceApi.dataclient.domain;

import com.eric.governanceApi.governanceApi.shared.event.AccessChangeListener;
import jakarta.persistence.EntityListeners;

import java.io.Serializable;
import java.time.Instant;

import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MapsId;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;

// One group in a data client's scope
@Entity
@EntityListeners(AccessChangeListener.class)
@Table(name = "data_client_groups")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class DataClientGroup {

    @Embeddable
    @Getter
    @NoArgsConstructor
    @EqualsAndHashCode
    public static class Key implements Serializable {
        @Column(name = "data_client_id")
        private Long dataClientId;
        @Column(name = "group_id")
        private Long groupId;
    }

    @EmbeddedId
    private Key id = new Key();

    @ManyToOne(fetch = FetchType.LAZY)
    @MapsId("dataClientId")
    @JoinColumn(name = "data_client_id")
    private DataClient dataClient;

    @ManyToOne(fetch = FetchType.LAZY)
    @MapsId("groupId")
    @JoinColumn(name = "group_id")
    private DeviceGroup group;

    @Column(name = "added_at", nullable = false, updatable = false)
    private Instant addedAt;

    @Column(name = "added_by_actor_id", updatable = false, length = 36)
    private String addedByActorId;

    @Column(name = "added_by_username", updatable = false, length = 150)
    private String addedByUsername;

    DataClientGroup(DataClient dataClient, DeviceGroup group, String actorId, String username) {
        this.dataClient = dataClient;
        this.group = group;
        this.addedByActorId = actorId;
        this.addedByUsername = username;
    }

    @PrePersist
    private void prePersist() {
        if (addedAt == null) addedAt = Instant.now();
    }
}
