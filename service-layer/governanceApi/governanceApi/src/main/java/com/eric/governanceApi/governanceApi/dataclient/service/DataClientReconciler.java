package com.eric.governanceApi.governanceApi.dataclient.service;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.dataclient.client.DataClientKeycloak;
import com.eric.governanceApi.governanceApi.dataclient.client.DataClientKeycloak.KeycloakClientRef;
import com.eric.governanceApi.governanceApi.dataclient.domain.DataClient;
import com.eric.governanceApi.governanceApi.dataclient.repository.DataClientRepository;

import lombok.extern.slf4j.Slf4j;

// Removes Keycloak clients a revoke or a failed create could not delete; never touches anything it did not create
@Slf4j
@Component
public class DataClientReconciler {

    // Only ids this platform generates (DataClientService.newClientId)
    private static final Pattern OURS = Pattern.compile("data-[a-z0-9-]+-[0-9a-f]{6}");

    private final DataClientKeycloak keycloak;
    private final DataClientRepository repository;
    // unknown to the database on the previous run: may be a create still committing, so it waits one round
    private Set<String> suspects = new HashSet<>();

    public DataClientReconciler(DataClientKeycloak keycloak, DataClientRepository repository) {
        this.keycloak = keycloak;
        this.repository = repository;
    }

    @Scheduled(initialDelayString = "${app.dataclient.reconcile-initial-ms:60000}", fixedDelayString = "${app.dataclient.reconcile-ms:3600000}")
    @Transactional(readOnly = true)
    public synchronized void reconcile() {
        Set<String> stillUnknown = new HashSet<>();
        for (KeycloakClientRef ref : keycloak.list()) {
            if (!OURS.matcher(ref.clientId()).matches()) continue;
            Optional<DataClient> known = repository.findByClientId(ref.clientId());
            if (known.isPresent()) {
                if (!known.get().isEnabled()) remove(ref, "revoked");
            } else if (suspects.contains(ref.clientId())) {
                remove(ref, "orphan");
            } else {
                stillUnknown.add(ref.clientId());
            }
        }
        suspects = stillUnknown;
    }

    private void remove(KeycloakClientRef ref, String why) {
        try {
            keycloak.delete(ref.internalId());
            log.info("Cliente de dados {} ({}) removido do Keycloak", ref.clientId(), why);
        } catch (RuntimeException e) {
            log.warn("Cliente de dados {} ({}) não foi removido do Keycloak: {}", ref.clientId(), why, e.getMessage());
        }
    }
}
