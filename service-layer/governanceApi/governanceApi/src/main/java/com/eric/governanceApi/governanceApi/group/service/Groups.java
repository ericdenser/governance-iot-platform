package com.eric.governanceApi.governanceApi.group.service;

import java.util.List;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Set;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroupMembership;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.group.repository.DeviceGroupMembershipRepository;
import com.eric.governanceApi.governanceApi.group.repository.DeviceGroupRepository;
import com.eric.governanceApi.governanceApi.group.repository.UserGroupAssignmentRepository;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;

import lombok.RequiredArgsConstructor;

// What other modules may ask the group module: who belongs where and which device is in which group
@Service
@RequiredArgsConstructor
public class Groups {

    private static final List<GroupRole> MEMBER_OR_OWNER = List.of(GroupRole.MEMBER, GroupRole.OWNER);

    private final DeviceGroupRepository groups;
    private final DeviceGroupMembershipRepository memberships;
    private final UserGroupAssignmentRepository assignments;

    public List<String> of(String userId) {
        return userId == null ? List.of() : assignments.findGroupUuidsByKeycloakUserId(userId);
    }

    public List<String> managedBy(String userId) {
        return userId == null ? List.of() : assignments.findGroupUuidsByKeycloakUserIdAndRoles(userId, MEMBER_OR_OWNER);
    }

    public List<String> ownedBy(String userId) {
        return userId == null ? List.of() : assignments.findGroupUuidsByKeycloakUserIdAndRoles(userId, List.of(GroupRole.OWNER));
    }

    public boolean canManage(String userId, String groupId) {
        return userId != null && assignments.findByIdKeycloakUserIdAndGroupGroupId(userId, groupId)
                .map(a -> MEMBER_OR_OWNER.contains(a.getRole()))
                .orElse(false);
    }

    // MEMBER or OWNER of any group the device is in
    public boolean canCommand(String userId, String deviceId) {
        return userId != null && assignments.countByUserAndDeviceWithRoles(userId, deviceId, MEMBER_OR_OWNER) > 0;
    }

    // Any role in any group the device is in
    public boolean canSee(String userId, String deviceId) {
        return userId != null && memberships.countAccessibleByDeviceAndUser(deviceId, userId) > 0;
    }

    // group UUID -> deviceIds in it
    public Map<String, Set<String>> deviceIdsByGroup() {
        return pairs(memberships.findAllGroupDevicePairs());
    }

    // keycloakUserId -> group UUIDs where the user has any role
    public Map<String, Set<String>> groupIdsByUser() {
        return pairs(assignments.findAllUserGroupPairs());
    }

    private static Map<String, Set<String>> pairs(List<Object[]> rows) {
        Map<String, Set<String>> out = new HashMap<>();
        for (Object[] r : rows) out.computeIfAbsent((String) r[0], k -> new HashSet<>()).add((String) r[1]);
        return out;
    }

    public Optional<DeviceGroup> find(String groupId) {
        return groups.findByGroupId(groupId);
    }

    public List<DeviceGroup> ofDevice(Long deviceDbId) {
        return memberships.findByDeviceId(deviceDbId).stream().map(DeviceGroupMembership::getGroup).toList();
    }

    public void addDevice(Device device, String groupId, String actorId, String actorUsername) {
        DeviceGroup group = groups.findByGroupId(groupId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.GROUP_NOT_FOUND,
                        "Grupo " + groupId + " não encontrado."));
        memberships.save(new DeviceGroupMembership(device, group, actorId, actorUsername));
    }

    public void removeDevice(Long deviceDbId) {
        memberships.deleteByDeviceId(deviceDbId);
    }
}
