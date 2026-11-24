package com.eric.governanceApi.governanceApi.device.dto;

public record CreatedKeycloakClient(
    String internalId,
    String clientId,
    String clientSecret
) {
    
}
