package com.eric.governanceApi.governanceApi.group.dto;

import com.eric.governanceApi.governanceApi.shared.web.ValidationPatterns;

import com.eric.governanceApi.governanceApi.group.domain.GroupRole;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record AssignUserRequest(

        @NotBlank
        @Pattern(regexp = ValidationPatterns.UUID_REGEX, message = "keycloakUserId " + ValidationPatterns.UUID_MESSAGE)
        String keycloakUserId,

        @NotNull
        GroupRole role
) {}
