package com.eric.governanceApi.governanceApi.shared.keycloak;

import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException;

// Access token of the gov-api service account for the Keycloak Admin API
@Component
public class KeycloakAdminToken {

    private final OAuth2AuthorizedClientManager authorizedClientManager;

    public KeycloakAdminToken(OAuth2AuthorizedClientManager authorizedClientManager) {
        this.authorizedClientManager = authorizedClientManager;
    }

    public String get() {
        OAuth2AuthorizeRequest req = OAuth2AuthorizeRequest
            .withClientRegistrationId("gov-api")
            .principal("gov-api")
            .build();

        OAuth2AuthorizedClient client = authorizedClientManager.authorize(req);
        if (client == null) {
            throw new InfrastructureException(ErrorCode.KEYCLOAK_CLIENT_ERROR, "Failed authorizing gov-api (verify client_secret and credentials)");
        }
        return client.getAccessToken().getTokenValue();
    }
}
