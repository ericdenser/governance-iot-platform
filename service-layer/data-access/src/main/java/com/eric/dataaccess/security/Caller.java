package com.eric.dataaccess.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

// Who is asking: the token subject, and whether the platform made it an admin (a data reader never is)
public record Caller(String sub, boolean admin) {

    public static final String ADMIN = "ROLE_ADMIN";

    public static Caller from(Authentication auth) {
        boolean admin = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch(ADMIN::equals);
        return new Caller(auth.getName(), admin);
    }
}
