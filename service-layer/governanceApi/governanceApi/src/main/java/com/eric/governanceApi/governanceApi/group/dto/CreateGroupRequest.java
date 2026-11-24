package com.eric.governanceApi.governanceApi.group.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateGroupRequest(
        
        @NotBlank @Size(max = 50) 
        String name,

        @Size(max = 500) 
        String description
) {}
