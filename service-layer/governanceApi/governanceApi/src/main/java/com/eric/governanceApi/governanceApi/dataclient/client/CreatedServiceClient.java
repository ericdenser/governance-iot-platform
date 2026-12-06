package com.eric.governanceApi.governanceApi.dataclient.client;

// What Keycloak gave back for a new data client; the secret is shown once and never stored
public record CreatedServiceClient(String clientId, String internalId, String serviceAccountSub, String secret) {}
