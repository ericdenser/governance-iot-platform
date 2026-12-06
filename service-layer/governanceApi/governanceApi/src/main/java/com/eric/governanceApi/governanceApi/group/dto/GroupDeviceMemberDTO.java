package com.eric.governanceApi.governanceApi.group.dto;

import java.time.Instant;

import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroupMembership;

public record GroupDeviceMemberDTO(
        String deviceId,
        String name,
        DeviceStatus status,
        String addedByUsername,
        String addedByActorId,
        Instant addedAt,
        Integer otherGroupCount
) {
    // otherGroupCount: admins only (null otherwise), so nobody learns about groups they are not in
    public static GroupDeviceMemberDTO from(DeviceGroupMembership m, Integer otherGroupCount) {
        return new GroupDeviceMemberDTO(
                m.getDevice().getDeviceId(),
                m.getDevice().getName(),
                m.getDevice().getStatus(),
                m.getAddedByUsername(),
                m.getAddedByActorId(),
                m.getAddedAt(),
                otherGroupCount
        );
    }
}
