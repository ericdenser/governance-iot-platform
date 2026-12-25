package com.eric.governanceApi.governanceApi.device.client;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException;
import com.eric.governanceApi.governanceApi.device.dto.CreatedKeycloakClient;
import com.eric.governanceApi.governanceApi.shared.keycloak.KeycloakAdminToken;
import com.eric.governanceApi.governanceApi.shared.keycloak.ServiceAccountRoles;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class KeycloakDeviceClientService {
    
    private final RestClient restClient;
    private final KeycloakAdminToken keycloakAdminToken;

    @Value("${keycloak.url}")
    private String keycloakAdminUrl;

    // Janela de acesso pós-revoke = deviceTokenLifespanS + acl_cache_seconds do broker.
    // Default 300s (5min). Reduzir aumenta refresh calls no Keycloak.
    @Value("${device.token.lifespan-s:300}")
    private int deviceTokenLifespanS;


    private final ServiceAccountRoles roles;

    public KeycloakDeviceClientService(RestClient restClient, KeycloakAdminToken adminToken, ServiceAccountRoles roles) {
        this.restClient = restClient;
        this.keycloakAdminToken = adminToken;
        this.roles = roles;
    }


    public CreatedKeycloakClient createClient(String deviceUuid) {
        String adminToken = keycloakAdminToken.get();
        String location; // contem o internalId

        // POST para criar o client
        try {
            location = restClient.post()
                    .uri(keycloakAdminUrl + "/clients")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                        "clientId", deviceUuid,
                        "protocol", "openid-connect",
                        "publicClient", false,
                        "serviceAccountsEnabled", true,
                        "standardFlowEnabled", false,
                        "directAccessGrantsEnabled", false,
                        // the token carries no role: only the client id matters
                        "fullScopeAllowed", false,
                        "attributes", Map.of("access.token.lifespan", String.valueOf(deviceTokenLifespanS))
                    ))
                    .retrieve()
                    .toBodilessEntity()
                    .getHeaders()
                    .getFirst(HttpHeaders.LOCATION);
        } catch (HttpClientErrorException e) {
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR,
                "Keycloack createClient failed (" + e.getStatusCode() + "): " + e.getResponseBodyAsString(), e);
        }

        if (location == null ||location.isBlank()) {
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak did not return Location header in POST /clients");
        }
        String internalId = location.substring(location.lastIndexOf('/') + 1);

        String secret;
        try {
            // GET no client para buscar a secret
            @SuppressWarnings("rawtypes")
            Map resp = restClient.get()
                    .uri(keycloakAdminUrl + "/clients/{id}/client-secret", internalId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                    .retrieve()
                    .body(Map.class);
            if (resp == null || resp.get("value") == null) {
                throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak returned empty client-secret for internalId=" + internalId);
            }
            secret = resp.get("value").toString();
            // the device token must not carry ROLE_USER from the realm default role
            roles.dropDefaultRole(adminToken, internalId);
        } catch (RestClientException | InfrastructureException e) {
            deleteClient(internalId);
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR,
                "Keycloak device client setup failed for " + deviceUuid + ": " + e.getMessage(), e);
        }

        log.info("Keycloak client created: deviceUuid={} internalId={}", deviceUuid, internalId);
        return new CreatedKeycloakClient(internalId, deviceUuid, secret);
    }

    public void deleteClient(String internalId) {
        if (internalId == null || internalId.isBlank()) {
            log.warn("deleteClient called for empty internalId, ignoring.");
            return;
        }

        String adminToken = keycloakAdminToken.get();

        try {
            restClient.delete()
                .uri(keycloakAdminUrl + "/clients/{id}", internalId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)
                .retrieve()
                .toBodilessEntity();
            
                log.info("Keycloak client deleted: internalId={}", internalId);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
                log.warn("DELETE Keycloak client {} failed, it dont exist", internalId);
                return;
            }
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Keycloak deleteClient failed (" + e.getStatusCode() + "): "
                                            + e.getResponseBodyAsString(), e);
        }
    }


}