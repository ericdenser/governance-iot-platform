package com.eric.governanceApi.governanceApi.dataclient.client;

import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException;
import com.eric.governanceApi.governanceApi.shared.keycloak.KeycloakAdminToken;

import lombok.extern.slf4j.Slf4j;

// Keycloak side of a data client: a confidential service client whose account only has the data reader role
@Slf4j
@Component
public class DataClientKeycloak {

    static final String DATA_READER_ROLE = "ROLE_DATA_READER";
    static final String DEFAULT_ROLE = "default-roles-iot-bff";
    private static final int TOKEN_LIFESPAN_S = 300;

    private final RestClient restClient;
    private final KeycloakAdminToken adminToken;
    private final String adminUrl;

    public DataClientKeycloak(RestClient restClient, KeycloakAdminToken adminToken,
                              @Value("${keycloak.url}") String adminUrl) {
        this.restClient = restClient;
        this.adminToken = adminToken;
        this.adminUrl = adminUrl;
    }

    public CreatedServiceClient create(String clientId) {
        String token = adminToken.get();
        String internalId = createClient(token, clientId);
        try {
            String secret = (String) get(token, "/clients/{id}/client-secret", internalId).get("value");
            String sub = (String) get(token, "/clients/{id}/service-account-user", internalId).get("id");
            mapRealmRole(token, HttpMethod.POST, sub, get(token, "/roles/{name}", DATA_READER_ROLE));
            mapRealmRole(token, HttpMethod.DELETE, sub, get(token, "/roles/{name}", DEFAULT_ROLE));
            log.info("Data client created in Keycloak: clientId={} internalId={}", clientId, internalId);
            return new CreatedServiceClient(clientId, internalId, sub, secret);
        } catch (RestClientException | InfrastructureException e) {
            // never leave a half-configured client behind (it would still carry ROLE_USER)
            delete(internalId);
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR,
                    "Keycloak data client setup failed for " + clientId + ": " + e.getMessage(), e);
        }
    }

    public String rotateSecret(String internalId) {
        try {
            Map<?, ?> resp = restClient.post()
                    .uri(adminUrl + "/clients/{id}/client-secret", internalId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken.get())
                    .retrieve()
                    .body(Map.class);
            if (resp == null || resp.get("value") == null) {
                throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak returned no secret for " + internalId);
            }
            return resp.get("value").toString();
        } catch (RestClientException e) {
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak rotate secret failed: " + e.getMessage(), e);
        }
    }

    public void delete(String internalId) {
        try {
            restClient.delete()
                    .uri(adminUrl + "/clients/{id}", internalId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken.get())
                    .retrieve()
                    .toBodilessEntity();
            log.info("Data client deleted in Keycloak: internalId={}", internalId);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
                log.warn("Data client {} was already gone from Keycloak", internalId);
                return;
            }
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak delete client failed: " + e.getMessage(), e);
        }
    }

    private String createClient(String token, String clientId) {
        String location;
        try {
            location = restClient.post()
                    .uri(adminUrl + "/clients")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                        "clientId", clientId,
                        "protocol", "openid-connect",
                        "publicClient", false,
                        "serviceAccountsEnabled", true,
                        "standardFlowEnabled", false,
                        "directAccessGrantsEnabled", false,
                        "attributes", Map.of("access.token.lifespan", String.valueOf(TOKEN_LIFESPAN_S))
                    ))
                    .retrieve()
                    .toBodilessEntity()
                    .getHeaders()
                    .getFirst(HttpHeaders.LOCATION);
        } catch (RestClientException e) {
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak create client failed: " + e.getMessage(), e);
        }
        if (location == null || location.isBlank()) {
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak did not return Location for " + clientId);
        }
        return location.substring(location.lastIndexOf('/') + 1);
    }

    private Map<?, ?> get(String token, String path, String arg) {
        Map<?, ?> body = restClient.get()
                .uri(adminUrl + path, arg)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve()
                .body(Map.class);
        if (body == null) {
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak returned nothing for " + path);
        }
        return body;
    }

    private void mapRealmRole(String token, HttpMethod method, String userId, Map<?, ?> role) {
        restClient.method(method)
                .uri(adminUrl + "/users/{id}/role-mappings/realm", userId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .body(List.of(Map.of("id", role.get("id"), "name", role.get("name"))))
                .retrieve()
                .toBodilessEntity();
    }
}
