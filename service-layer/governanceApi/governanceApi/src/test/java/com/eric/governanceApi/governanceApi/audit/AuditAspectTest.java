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

    public record Package(String deviceName, String wifiPass, String wifiPass2) {}

    public static class Creator {
        @Auditable(action = AuditAction.FLASH_PACKAGE_GENERATED, targetType = "DEVICE")
        public void generate(Package request) {
        }

        @Auditable(action = AuditAction.DATA_CLIENT_CREATED, targetType = "DATA_CLIENT", targetIdFromResult = true)
        public Created create(String name) {
            return new Created("data-" + name);
        }
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static Creator audited(AuditService audit) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("admin-1").claim("preferred_username", "admin")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of()));
        AspectJProxyFactory factory = new AspectJProxyFactory(new Creator());
        factory.addAspect(new AuditAspect(audit));
        return factory.getProxy();
    }

    @Test
    void createdResourceIsTheTarget() {
        AuditService audit = mock(AuditService.class);

        audited(audit).create("x");

        verify(audit).record(eq("admin-1"), eq("admin"), eq(AuditAction.DATA_CLIENT_CREATED), eq("DATA_CLIENT"),
                eq("data-x"), any(), anyBoolean(), any());
    }

    @Test
    void passwordsNeverReachTheAuditLog() {
        AuditService audit = mock(AuditService.class);

        audited(audit).generate(new Package("dev", "first-password", null));

        verify(audit).record(any(), any(), eq(AuditAction.FLASH_PACKAGE_GENERATED), any(), any(),
                eq("[{\"deviceName\":\"dev\",\"wifiPass\":\"***\",\"wifiPass2\":null}]"), anyBoolean(), any());
    }
}
