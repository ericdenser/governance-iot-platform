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
