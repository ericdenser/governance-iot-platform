package com.eric.governanceApi.governanceApi.dataclient.domain;

import com.eric.governanceApi.governanceApi.shared.event.AccessChangeListener;
import jakarta.persistence.EntityListeners;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.persistence.AuthoredEntity;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

// Service credential of a user project: reads the devices of the groups in its scope, nothing else
@Entity
@EntityListeners(AccessChangeListener.class)
@Table(name = "data_clients")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class DataClient extends AuthoredEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "client_id", nullable = false, unique = true, updatable = false, length = 100)
    private String clientId;

    @Column(name = "keycloak_internal_id", nullable = false, updatable = false, length = 64)
    private String keycloakInternalId;

    @Column(name = "service_account_sub", nullable = false, unique = true, updatable = false, length = 36)
    private String serviceAccountSub;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @Column(name = "revoked_by_actor_id", length = 36)
    private String revokedByActorId;

    @Column(name = "revoked_by_username", length = 150)
    private String revokedByUsername;

    @OneToMany(mappedBy = "dataClient", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<DataClientGroup> groups = new ArrayList<>();

    public DataClient(String clientId, String keycloakInternalId, String serviceAccountSub, String name) {
        this.clientId = clientId;
        this.keycloakInternalId = keycloakInternalId;
        this.serviceAccountSub = serviceAccountSub;
        this.name = name;
    }

    @PrePersist
    private void prePersist() {
        if (createdAt == null) createdAt = Instant.now();
    }

    // Keeps the groups still in scope (and when they were added), adds the new ones
    public void replaceGroups(List<DeviceGroup> scope, String actorId, String username) {
        groups.removeIf(g -> scope.stream().noneMatch(s -> s.getId().equals(g.getGroup().getId())));
        for (DeviceGroup g : scope) {
            boolean present = groups.stream().anyMatch(dg -> dg.getGroup().getId().equals(g.getId()));
            if (!present) groups.add(new DataClientGroup(this, g, actorId, username));
        }
    }

    public void revoke(String actorId, String username) {
        if (!enabled) {
            throw new ConflictException(ErrorCode.DATA_CLIENT_REVOKED, "Cliente de dados " + clientId + " já foi revogado.");
        }
        enabled = false;
        revokedAt = Instant.now();
        revokedByActorId = actorId;
        revokedByUsername = username;
    }
}
