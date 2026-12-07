package com.eric.governanceApi.governanceApi.audit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.audit.service.AuditAspect;
import com.eric.governanceApi.governanceApi.audit.service.AuditService;

// When the target only exists after the call (a created resource), the audit row takes it from the result
class AuditAspectTest {

    public record Created(String id) implements AuditTarget {
        public String auditTargetId() {
            return id;
        }
    }

    public static class Creator {
        @Auditable(action = AuditAction.DATA_CLIENT_CREATED, targetType = "DATA_CLIENT", targetIdFromResult = true)
        public Created create(String name) {
            return new Created("data-" + name);
        }
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void createdResourceIsTheTarget() {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("admin-1").claim("preferred_username", "admin")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of()));
        AuditService audit = mock(AuditService.class);
        AspectJProxyFactory factory = new AspectJProxyFactory(new Creator());
        factory.addAspect(new AuditAspect(audit));
        Creator proxy = factory.getProxy();

        proxy.create("x");

        verify(audit).record(eq("admin-1"), eq("admin"), eq(AuditAction.DATA_CLIENT_CREATED), eq("DATA_CLIENT"),
                eq("data-x"), any(), anyBoolean(), any());
    }
}
