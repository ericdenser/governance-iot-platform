package com.eric.governanceApi.governanceApi.dataclient.service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.dataclient.repository.DataClientRepository;

// What other modules may ask the data client module
@Service
public class DataClients {

    private final DataClientRepository repository;

    public DataClients(DataClientRepository repository) {
        this.repository = repository;
    }

    // A group still read by an active data client cannot be deleted (its scope would silently shrink)
    @org.springframework.context.event.EventListener
    @Transactional(readOnly = true)
    public void onGroupDeleting(com.eric.governanceApi.governanceApi.shared.event.GroupDeleting event) {
        if (repository.existsActiveWithGroup(event.groupId())) {
            throw new com.eric.governanceApi.governanceApi.shared.exception.ConflictException(
                com.eric.governanceApi.governanceApi.shared.exception.ErrorCode.GROUP_IN_USE_BY_DATA_CLIENT,
                "O grupo é lido por um cliente de dados ativo. Tire o grupo do cliente em Integrações antes de excluir.");
        }
    }

    // Service account sub -> group UUIDs it may read; revoked clients are left out
    @Transactional(readOnly = true)
    public Map<String, Set<String>> groupIdsByActiveClient() {
        Map<String, Set<String>> out = new HashMap<>();
        for (Object[] row : repository.findActiveScopes()) {
            out.computeIfAbsent((String) row[0], k -> new HashSet<>()).add((String) row[1]);
        }
        return out;
    }
}
