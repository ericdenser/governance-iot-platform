package com.eric.governanceApi.governanceApi.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withCreatedEntity;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.URI;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.eric.governanceApi.governanceApi.device.client.KeycloakDeviceClientService;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException;
import com.eric.governanceApi.governanceApi.shared.keycloak.KeycloakAdminToken;
import com.eric.governanceApi.governanceApi.shared.keycloak.ServiceAccountRoles;

// A device client is a service client without the realm default role, so its token never carries ROLE_USER
class KeycloakDeviceClientServiceTest {

    private static final String ADMIN = "http://kc/admin/realms/iot";

    private MockRestServiceServer server;
    private KeycloakDeviceClientService keycloak;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        KeycloakAdminToken token = mock(KeycloakAdminToken.class);
        when(token.get()).thenReturn("adm");
        RestClient rest = builder.build();
        keycloak = new KeycloakDeviceClientService(rest, token, new ServiceAccountRoles(rest, ADMIN));
        ReflectionTestUtils.setField(keycloak, "keycloakAdminUrl", ADMIN);
        ReflectionTestUtils.setField(keycloak, "deviceTokenLifespanS", 300);
    }

    private void expectClientAndSecret() {
        server.expect(requestTo(ADMIN + "/clients")).andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"fullScopeAllowed\":false}"))
                .andRespond(withCreatedEntity(URI.create(ADMIN + "/clients/int-9")));
        server.expect(requestTo(ADMIN + "/clients/int-9/client-secret")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"value\":\"dev-secret\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN + "/clients/int-9/service-account-user")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"id\":\"sa-9\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN)).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"defaultRole\":{\"id\":\"d1\",\"name\":\"default-roles-iot\"}}", MediaType.APPLICATION_JSON));
    }

    @Test
    void deviceClientIsCreatedWithoutTheDefaultRole() {
        expectClientAndSecret();
        server.expect(requestTo(ADMIN + "/users/sa-9/role-mappings/realm")).andExpect(method(HttpMethod.DELETE))
                .andExpect(content().json("[{\"id\":\"d1\",\"name\":\"default-roles-iot\"}]"))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        var created = keycloak.createClient("dev-uuid");

        assertEquals("dev-secret", created.clientSecret());
        server.verify();
    }

    @Test
    void failureAfterCreationDeletesTheDeviceClient() {
        expectClientAndSecret();
        server.expect(requestTo(ADMIN + "/users/sa-9/role-mappings/realm")).andExpect(method(HttpMethod.DELETE))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));
        server.expect(requestTo(ADMIN + "/clients/int-9")).andExpect(method(HttpMethod.DELETE))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        InfrastructureException e = assertThrows(InfrastructureException.class, () -> keycloak.createClient("dev-uuid"));

        assertEquals(ErrorCode.KEYCLOAK_CLIENT_ERROR, e.getErrorCode());
        server.verify();
    }
}
