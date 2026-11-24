package com.eric.governanceApi.governanceApi.shared.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

// Caller of the current request, read from the security context
public final class CurrentUser {

    private CurrentUser() {}

    public static boolean isAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
    }

    public static String id() {
        Jwt jwt = jwt();
        return jwt != null ? jwt.getSubject() : null;
    }

    public static String username() {
        Jwt jwt = jwt();
        return jwt != null ? jwt.getClaimAsString("preferred_username") : null;
    }

    private static Jwt jwt() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getPrincipal() instanceof Jwt jwt ? jwt : null;
    }
}
