package com.eric.governanceApi.governanceApi.audit.service;

import org.springframework.core.NestedRuntimeException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.audit.domain.AuditLog;
import com.eric.governanceApi.governanceApi.audit.repository.AuditLogRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuditService {

    private final AuditLogRepository auditLogRepository;

    @Async
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String actorId, String actorUsername, AuditAction action,
                       String targetType, String targetId, String details,
                       boolean success, String errorMessage) {
        try {
            AuditLog entry = new AuditLog();
            entry.setActorId(actorId);
            entry.setActorUsername(actorUsername);
            entry.setAction(action);
            entry.setTargetType(targetType);
            entry.setTargetId(targetId);
            entry.setDetails(details);
            entry.setSuccess(success);
            entry.setErrorMessage(errorMessage);
            auditLogRepository.save(entry);
        } catch (Exception e) {
            // an outage is one line; anything else is a bug and keeps its stack trace
            log.warn("Falha ao registrar audit log para acao {}: {}", action, e.getMessage(),
                    e instanceof NestedRuntimeException ? null : e);
        }
    }
}
