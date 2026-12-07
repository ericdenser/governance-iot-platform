package com.eric.governanceApi.governanceApi.shared.keycloak;

import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException;

// Service accounts (devices, data clients) must not inherit the realm default role, which grants ROLE_USER
@Component
public class ServiceAccountRoles {

    private final RestClient restClient;
    private final String adminUrl;

    public ServiceAccountRoles(RestClient restClient, @Value("${keycloak.url}") String adminUrl) {
        this.restClient = restClient;
        this.adminUrl = adminUrl;
    }

    public String serviceAccountUserId(String token, String clientInternalId) {
        Object id = get(token, adminUrl + "/clients/{id}/service-account-user", clientInternalId).get("id");
        if (id == null) throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "No service account for client " + clientInternalId);
        return id.toString();
    }

    public void dropDefaultRole(String token, String clientInternalId) {
        dropDefaultRoleOfUser(token, serviceAccountUserId(token, clientInternalId));
    }

    // The default role's name is realm-specific (default-roles-<realm>), so it is read from the realm itself
    public void dropDefaultRoleOfUser(String token, String userId) {
        if (!(get(token, adminUrl, null).get("defaultRole") instanceof Map<?, ?> role) || role.get("id") == null) {
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Realm has no default role");
        }
        restClient.method(HttpMethod.DELETE)
                .uri(adminUrl + "/users/{id}/role-mappings/realm", userId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .body(List.of(Map.of("id", role.get("id"), "name", role.get("name"))))
                .retrieve()
                .toBodilessEntity();
    }

    private Map<?, ?> get(String token, String uri, String arg) {
        Map<?, ?> body = (arg == null ? restClient.get().uri(uri) : restClient.get().uri(uri, arg))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve()
                .body(Map.class);
        if (body == null) throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak returned nothing for " + uri);
        return body;
    }
}
