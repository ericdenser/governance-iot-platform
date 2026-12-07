package com.eric.dataaccess.security;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

// Same token rules as the govApi: access tokens only, Keycloak client roles count
class JwtConfigTest {

    private final JwtConfig config = new JwtConfig();

    private static Jwt token(String typ, Map<String, Object> claims) {
        Jwt.Builder b = Jwt.withTokenValue("t").header("alg", "RS256").subject("s")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).claim("typ", typ);
        claims.forEach(b::claim);
        return b.build();
    }

    @Test
    void idTokenIsRejected() {
        assertTrue(JwtConfig.BEARER_ONLY.validate(token("ID", Map.of())).hasErrors());
        assertFalse(JwtConfig.BEARER_ONLY.validate(token("Bearer", Map.of())).hasErrors());
    }

    @Test
    void clientRoleAdminBecomesRoleAdmin() {
        Jwt jwt = token("Bearer", Map.of("resource_access", Map.of("iot-bff", Map.of("roles", List.of("ROLE_ADMIN")))));
        var auth = config.jwtAuthenticationConverter().convert(jwt);
        assertTrue(auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch("ROLE_ADMIN"::equals));
        assertTrue(Caller.from(auth).admin());
    }

    @Test
    void adminFromAnotherClientIsNotAdmin() {
        Jwt jwt = token("Bearer", Map.of("resource_access", Map.of("some-service", Map.of("roles", List.of("ROLE_ADMIN")))));
        assertFalse(Caller.from(config.jwtAuthenticationConverter().convert(jwt)).admin());
    }

    @Test
    void realmAdminRoleCounts() {
        Jwt jwt = token("Bearer", Map.of("realm_access", Map.of("roles", List.of("ROLE_ADMIN"))));
        assertTrue(Caller.from(config.jwtAuthenticationConverter().convert(jwt)).admin());
    }

    @Test
    void dataReaderIsNotAdmin() {
        Jwt jwt = token("Bearer", Map.of("realm_access", Map.of("roles", List.of("ROLE_DATA_READER"))));
        var auth = (JwtAuthenticationToken) config.jwtAuthenticationConverter().convert(jwt);
        assertFalse(Caller.from(auth).admin());
    }
}
