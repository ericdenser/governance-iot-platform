package com.eric.governanceApi.governanceApi.group.dto;

import com.eric.governanceApi.governanceApi.group.domain.GroupRole;

import jakarta.validation.constraints.NotNull;

public record UpdateGroupRoleRequest(
        @NotNull GroupRole role
) {}
