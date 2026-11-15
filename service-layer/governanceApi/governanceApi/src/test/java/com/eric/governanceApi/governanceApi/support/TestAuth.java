package com.eric.governanceApi.governanceApi.support;

import java.util.List;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

// Puts a logged-in user in the security context, the way the services read it
public final class TestAuth {

    private TestAuth() {}

    public static void admin(String userId) {
        login(userId, "ROLE_ADMIN");
    }

    public static void user(String userId) {
        login(userId, "ROLE_USER");
    }

    public static void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void login(String userId, String role) {
        Jwt jwt = Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .subject(userId)
                .claim("preferred_username", userId + "-name")
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority(role))));
    }
}
