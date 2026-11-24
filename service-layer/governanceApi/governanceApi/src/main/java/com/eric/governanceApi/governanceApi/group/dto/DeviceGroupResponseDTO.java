package com.eric.governanceApi.governanceApi.group.dto;

import java.time.Instant;

import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;

public record DeviceGroupResponseDTO(
        String groupId,
        String name,
        String description,
        String createdByActorId,
        String createdByUsername,
        Instant createdAt,
        GroupRole myRole
) {
    public static DeviceGroupResponseDTO from(DeviceGroup g) {
        return new DeviceGroupResponseDTO(
                g.getGroupId(),
                g.getName(),
                g.getDescription(),
                g.getCreatedByActorId(),
                g.getCreatedByUsername(),
                g.getCreatedAt(),
                null
        );
    }

    public static DeviceGroupResponseDTO from(DeviceGroup g, GroupRole myRole) {
        return new DeviceGroupResponseDTO(
                g.getGroupId(),
                g.getName(),
                g.getDescription(),
                g.getCreatedByActorId(),
                g.getCreatedByUsername(),
                g.getCreatedAt(),
                myRole
        );
    }
}
