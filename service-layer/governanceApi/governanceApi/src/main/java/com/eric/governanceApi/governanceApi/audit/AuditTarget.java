package com.eric.governanceApi.governanceApi.audit;

// A result that names what an audited call created (used with @Auditable(targetIdFromResult = true))
public interface AuditTarget {
    String auditTargetId();
}
