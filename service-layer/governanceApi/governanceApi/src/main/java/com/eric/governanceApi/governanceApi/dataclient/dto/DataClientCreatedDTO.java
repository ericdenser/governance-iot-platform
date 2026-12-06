package com.eric.governanceApi.governanceApi.dataclient.dto;

// Shown once; the platform never stores the secret
public record DataClientCreatedDTO(DataClientDTO client, String clientSecret) {}
