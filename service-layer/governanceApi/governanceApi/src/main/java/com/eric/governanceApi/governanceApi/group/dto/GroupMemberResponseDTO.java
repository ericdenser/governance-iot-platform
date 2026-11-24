package com.eric.governanceApi.governanceApi.group.dto;

import java.time.Instant;

import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.group.domain.UserGroupAssignment;

public record GroupMemberResponseDTO(
        String keycloakUserId,
        GroupRole role,
        String assignedByActorId,
        String assignedByUsername,
        Instant assignedAt
) {
    public static GroupMemberResponseDTO from(UserGroupAssignment a) {
        return new GroupMemberResponseDTO(
                a.getId().getKeycloakUserId(),
                a.getRole(),
                a.getAssignedByActorId(),
                a.getAssignedByUsername(),
                a.getAssignedAt()
        );
    }
}
