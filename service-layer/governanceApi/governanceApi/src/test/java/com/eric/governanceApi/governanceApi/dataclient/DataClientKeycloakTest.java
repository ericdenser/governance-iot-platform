package com.eric.governanceApi.governanceApi.dataclient;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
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
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.eric.governanceApi.governanceApi.dataclient.client.CreatedServiceClient;
import com.eric.governanceApi.governanceApi.dataclient.client.DataClientKeycloak;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException;
import com.eric.governanceApi.governanceApi.shared.keycloak.KeycloakAdminToken;
import com.eric.governanceApi.governanceApi.shared.keycloak.ServiceAccountRoles;

// Data clients are Keycloak service clients that carry the data reader role and nothing from the default role
class DataClientKeycloakTest {

    private static final String ADMIN = "http://kc/admin/realms/iot";

    private MockRestServiceServer server;
    private DataClientKeycloak keycloak;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        KeycloakAdminToken token = mock(KeycloakAdminToken.class);
        when(token.get()).thenReturn("adm");
        RestClient rest = builder.build();
        keycloak = new DataClientKeycloak(rest, token, ADMIN, new ServiceAccountRoles(rest, ADMIN));
    }

    private void expectClientCreated() {
        server.expect(requestTo(ADMIN + "/clients")).andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer adm"))
                .andExpect(jsonPath("$.clientId").value("data-x"))
                .andExpect(jsonPath("$.serviceAccountsEnabled").value(true))
                .andExpect(jsonPath("$.publicClient").value(false))
                .andExpect(jsonPath("$.standardFlowEnabled").value(false))
                .andExpect(jsonPath("$.directAccessGrantsEnabled").value(false))
                .andExpect(jsonPath("$.fullScopeAllowed").value(false))
                .andRespond(withCreatedEntity(URI.create(ADMIN + "/clients/int-1")));
        server.expect(requestTo(ADMIN + "/clients/int-1/client-secret")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"value\":\"s3cr3t\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN + "/clients/int-1/service-account-user")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"id\":\"sub-1\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN + "/roles/ROLE_DATA_READER")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"id\":\"r1\",\"name\":\"ROLE_DATA_READER\"}", MediaType.APPLICATION_JSON));
    }

    @Test
    void createMakesAConfidentialServiceClientWithOnlyTheDataReaderRole() {
        expectClientCreated();
        server.expect(requestTo(ADMIN + "/users/sub-1/role-mappings/realm")).andExpect(method(HttpMethod.POST))
                .andExpect(content().json("[{\"id\":\"r1\",\"name\":\"ROLE_DATA_READER\"}]"))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));
        server.expect(requestTo(ADMIN + "/clients/int-1/scope-mappings/realm")).andExpect(method(HttpMethod.POST))
                .andExpect(content().json("[{\"id\":\"r1\",\"name\":\"ROLE_DATA_READER\"}]"))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));
        // the default role name comes from the realm, not from a constant
        server.expect(requestTo(ADMIN)).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"realm\":\"iot\",\"defaultRole\":{\"id\":\"d1\",\"name\":\"default-roles-iot\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN + "/users/sub-1/role-mappings/realm")).andExpect(method(HttpMethod.DELETE))
                .andExpect(content().json("[{\"id\":\"d1\",\"name\":\"default-roles-iot\"}]"))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        CreatedServiceClient created = keycloak.create("data-x");

        assertEquals(new CreatedServiceClient("data-x", "int-1", "sub-1", "s3cr3t"), created);
        server.verify();
    }

    @Test
    void aFailureAfterTheClientExistsDeletesItAndRethrows() {
        expectClientCreated();
        server.expect(requestTo(ADMIN + "/users/sub-1/role-mappings/realm")).andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));
        server.expect(requestTo(ADMIN + "/clients/int-1")).andExpect(method(HttpMethod.DELETE))
                .andRespond(withStatus(HttpStatus.NO_CONTENT));

        InfrastructureException e = assertThrows(InfrastructureException.class, () -> keycloak.create("data-x"));

        assertEquals(ErrorCode.KEYCLOAK_CLIENT_ERROR, e.getErrorCode());
        server.verify();
    }

    @Test
    void rotateSecretReturnsTheNewValue() {
        server.expect(requestTo(ADMIN + "/clients/int-1/client-secret")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"value\":\"novo\"}", MediaType.APPLICATION_JSON));

        assertEquals("novo", keycloak.rotateSecret("int-1"));
    }

    @Test
    void deleteOfAMissingClientIsIgnored() {
        server.expect(requestTo(ADMIN + "/clients/int-1")).andExpect(method(HttpMethod.DELETE))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertDoesNotThrow(() -> keycloak.delete("int-1"));
    }
}
