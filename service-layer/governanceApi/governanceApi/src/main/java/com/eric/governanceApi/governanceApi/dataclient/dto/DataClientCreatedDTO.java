package com.eric.governanceApi.governanceApi.dataclient.dto;

import com.eric.governanceApi.governanceApi.audit.AuditTarget;

// Shown once; the platform never stores the secret
public record DataClientCreatedDTO(DataClientDTO client, String clientSecret) implements AuditTarget {

    @Override
    public String auditTargetId() {
        return client.clientId();
    }
}
