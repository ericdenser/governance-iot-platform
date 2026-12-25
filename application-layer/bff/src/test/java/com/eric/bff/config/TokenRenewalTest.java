package com.eric.bff.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.sun.net.httpserver.HttpServer;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// The live stream is opened with ?scope=map; that is ours and must never reach Keycloak as an OAuth2 scope
@SpringBootTest(properties = {
    "KEYCLOAK_ISSUER_URI=http://localhost:1/realms/test",
    "KEYCLOAK_ADMIN_URL=http://localhost:1/admin/realms/test",
    "BFF_CLIENT_SECRET=test",
    "FRONTEND_URL=http://localhost:1",
    "GOVAPI_URL=http://localhost:1"
})
class TokenRenewalTest {

    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static final HttpServer KEYCLOAK = keycloak();

    // Answers like Keycloak: a scope it does not know refuses the renewal
    private static HttpServer keycloak() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                REQUESTS.add(form);
                boolean refused = form.contains("scope=map");
                byte[] body = (refused ? "{\"error\":\"invalid_scope\",\"error_description\":\"Invalid scopes: map\"}"
                        : "{\"access_token\":\"new\",\"refresh_token\":\"r2\",\"token_type\":\"Bearer\",\"expires_in\":300}").getBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(refused ? 400 : 200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void stub(DynamicPropertyRegistry registry) {
        registry.add("KEYCLOAK_INTERNAL_ISSUER_URI", () -> "http://127.0.0.1:" + KEYCLOAK.getAddress().getPort() + "/realms/test");
    }

    @AfterAll
    static void stop() {
        KEYCLOAK.stop(0);
    }

    @Autowired OAuth2AuthorizedClientManager manager;
    @Autowired OAuth2AuthorizedClientRepository clients;
    @Autowired ClientRegistrationRepository registrations;

    @Test
    void theScopeOfTheUrlIsNotSentToKeycloak() {
        var registration = registrations.findByRegistrationId("keycloak");
        var user = new DefaultOAuth2User(AuthorityUtils.NO_AUTHORITIES, Map.of("sub", "u1"), "sub");
        var principal = new OAuth2AuthenticationToken(user, AuthorityUtils.NO_AUTHORITIES, "keycloak");
        var request = new MockHttpServletRequest("GET", "/realtime/stream");
        request.setParameter("scope", "map");
        var response = new MockHttpServletResponse();
        Instant past = Instant.now().minusSeconds(600);
        clients.saveAuthorizedClient(new OAuth2AuthorizedClient(registration, "u1",
                new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "old", past, past.plusSeconds(300), Set.of("openid")),
                new OAuth2RefreshToken("r1", past)), principal, request, response);

        OAuth2AuthorizedClient renewed = manager.authorize(OAuth2AuthorizeRequest.withClientRegistrationId("keycloak")
                .principal(principal)
                .attribute(HttpServletRequest.class.getName(), request)
                .attribute(HttpServletResponse.class.getName(), response).build());

        assertEquals("new", renewed.getAccessToken().getTokenValue());
        assertEquals(1, REQUESTS.size());
        assertTrue(REQUESTS.getFirst().contains("grant_type=refresh_token"), REQUESTS.getFirst());
        assertFalse(REQUESTS.getFirst().contains("scope"), REQUESTS.getFirst());
        OAuth2AuthorizedClient saved = clients.loadAuthorizedClient("keycloak", principal, request);
        assertEquals("r2", saved.getRefreshToken().getTokenValue());
    }
}
