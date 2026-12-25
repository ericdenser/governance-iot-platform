package com.eric.bff.config;

import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.InteractiveAuthenticationSuccessEvent;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

// Who logged in; the user field is empty in this request, the session only starts now
@Slf4j
@Component
public class LoginLog {

    @EventListener
    void loggedIn(InteractiveAuthenticationSuccessEvent event) {
        if (event.getAuthentication().getPrincipal() instanceof OidcUser user) {
            log.info("Login de {}", user.getPreferredUsername());
        }
    }
}
