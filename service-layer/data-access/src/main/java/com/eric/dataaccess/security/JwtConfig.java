package com.eric.dataaccess.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

// Same validation as the govApi: keys from the internal Keycloak URL, "iss" checked against the public issuer
@Configuration
public class JwtConfig {

    // ID tokens and other token types are refused; only access tokens reach the routes
    public static final OAuth2TokenValidator<Jwt> BEARER_ONLY = jwt -> "Bearer".equals(jwt.getClaimAsString("typ"))
            ? OAuth2TokenValidatorResult.success()
            : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Only access tokens are accepted", null));

    @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}")
    private String issuerUri;

    @Value("${keycloak.internal-issuer-uri}")
    private String internalIssuerUri;

    // Client roles only count from the platform's own client; a role on any other client never makes an admin
    @Value("${data-access.admin-client:iot-bff}")
    private String adminClient = "iot-bff";

    @Bean
    public JwtDecoder jwtDecoder() {
        NimbusJwtDecoder decoder = NimbusJwtDecoder
                .withJwkSetUri(internalIssuerUri + "/protocol/openid-connect/certs")
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuerUri), BEARER_ONLY));
        return decoder;
    }

    @Bean
    public JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            List<String> roles = new ArrayList<>(rolesOf(jwt.getClaimAsMap("realm_access")));
            Map<String, Object> resourceAccess = jwt.getClaimAsMap("resource_access");
            if (resourceAccess != null && resourceAccess.get(adminClient) instanceof Map<?, ?> client) {
                roles.addAll(rolesOf(client));
            }
            return roles.stream()
                    .map(r -> r.toUpperCase().startsWith("ROLE_") ? r.toUpperCase() : "ROLE_" + r.toUpperCase())
                    .distinct()
                    .map(r -> (GrantedAuthority) new SimpleGrantedAuthority(r))
                    .toList();
        });
        return converter;
    }

    private static List<String> rolesOf(Map<?, ?> access) {
        if (access == null || !(access.get("roles") instanceof List<?> list)) return List.of();
        return list.stream().map(String::valueOf).toList();
    }
}
