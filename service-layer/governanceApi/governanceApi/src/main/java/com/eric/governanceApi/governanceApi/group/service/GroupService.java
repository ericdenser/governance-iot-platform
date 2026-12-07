package com.eric.governanceApi.governanceApi.group.service;

import java.util.List;
import java.util.HashMap;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.shared.security.CurrentUser;
import com.eric.governanceApi.governanceApi.audit.Auditable;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroupMembership;
import com.eric.governanceApi.governanceApi.group.domain.UserGroupAssignment;
import com.eric.governanceApi.governanceApi.group.dto.AssignUserRequest;
import com.eric.governanceApi.governanceApi.group.dto.CreateGroupRequest;
import com.eric.governanceApi.governanceApi.group.dto.UpdateGroupRoleRequest;
import com.eric.governanceApi.governanceApi.group.dto.DeviceGroupResponseDTO;
import com.eric.governanceApi.governanceApi.group.dto.GroupDeviceMemberDTO;
import com.eric.governanceApi.governanceApi.group.dto.GroupMemberResponseDTO;
import com.eric.governanceApi.governanceApi.group.repository.DeviceGroupMembershipRepository;
import com.eric.governanceApi.governanceApi.group.repository.DeviceGroupRepository;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.group.repository.UserGroupAssignmentRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class GroupService {

    private final DeviceGroupRepository groupRepository;
    private final DeviceGroupMembershipRepository membershipRepository;
    private final UserGroupAssignmentRepository assignmentRepository;
    private final Devices devices;
    private final org.springframework.context.ApplicationEventPublisher events;

    // ── Groups ────────────────────────────────────────────────────────────────

    @Auditable(action = AuditAction.GROUP_CREATED, targetType = "GROUP")
    @Transactional
    public DeviceGroupResponseDTO createGroup(CreateGroupRequest request) {
        if (groupRepository.existsByName(request.name())) {
            throw new ConflictException(ErrorCode.CONFLICT,
                "Grupo '" + request.name() + "' já existe.");
        }
        DeviceGroup group = new DeviceGroup();
        group.setName(request.name());
        group.setDescription(request.description());
        groupRepository.save(group);
        log.info("Grupo '{}' criado (groupId={})", group.getName(), group.getGroupId());
        return DeviceGroupResponseDTO.from(group);
    }

    @Transactional(readOnly = true)
    public List<DeviceGroupResponseDTO> listGroups(boolean all) {
        String actorId = CurrentUser.id();
        if (actorId == null || CurrentUser.isAdmin()) {
            return groupRepository.findAll().stream().map(DeviceGroupResponseDTO::from).toList();
        }
        // Non-admins only learn of their own groups, with or without all (other farms stay invisible)
        return assignmentRepository.findByIdKeycloakUserId(actorId).stream()
                .map(a -> DeviceGroupResponseDTO.from(a.getGroup(), a.getRole())).toList();
    }

    @Transactional(readOnly = true)
    public DeviceGroupResponseDTO getGroup(String groupId) {
        requireAssigned(groupId);
        return DeviceGroupResponseDTO.from(findGroupOrThrow(groupId));
    }

    @Auditable(action = AuditAction.GROUP_DELETED, targetType = "GROUP", targetIdArg = 0)
    @Transactional
    public void deleteGroup(String groupId) {
        DeviceGroup group = findGroupOrThrow(groupId);
        events.publishEvent(new com.eric.governanceApi.governanceApi.shared.event.GroupDeleting(groupId));
        groupRepository.delete(group);
        log.info("Grupo '{}' removido.", groupId);
    }

    // ── Device membership ─────────────────────────────────────────────────────

    @Auditable(action = AuditAction.DEVICE_ADDED_TO_GROUP, targetType = "DEVICE", targetIdArg = 1)
    @Transactional
    public void addDevice(String groupId, String deviceId) {
        requireMemberOrAbove(groupId);

        DeviceGroup group = findGroupOrThrow(groupId);
        // A non-admin can only bring in a device they already see, never one from another farm
        if (!CurrentUser.isAdmin() && membershipRepository.countAccessibleByDeviceAndUser(deviceId, CurrentUser.id()) == 0) {
            throw new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND, "Device " + deviceId + " não encontrado.");
        }
        Device device = devices.find(deviceId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND,
                    "Device " + deviceId + " não encontrado."));

        if (membershipRepository.existsByDeviceDeviceIdAndGroupGroupId(deviceId, groupId)) {
            throw new ConflictException(ErrorCode.GROUP_MEMBERSHIP_EXISTS,
                "Device " + deviceId + " já pertence ao grupo " + groupId + ".");
        }

        membershipRepository.save(new DeviceGroupMembership(device, group, CurrentUser.id(), CurrentUser.username()));
        log.info("Device {} adicionado ao grupo {}", deviceId, groupId);
    }

    @Auditable(action = AuditAction.DEVICE_REMOVED_FROM_GROUP, targetType = "DEVICE", targetIdArg = 1)
    @Transactional
    public void removeDevice(String groupId, String deviceId) {
        requireMemberOrAbove(groupId);

        DeviceGroupMembership membership = membershipRepository
                .findByDeviceDeviceIdAndGroupGroupId(deviceId, groupId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.RESOURCE_NOT_FOUND,
                        "Device " + deviceId + " não pertence ao grupo " + groupId + "."));
        membershipRepository.delete(membership);
        log.info("Device {} removido do grupo {}", deviceId, groupId);
    }

    @Transactional(readOnly = true)
    public List<GroupDeviceMemberDTO> listDevicesInGroup(String groupId) {
        DeviceGroup group = findGroupOrThrow(groupId);

        if (!CurrentUser.isAdmin()) {
            String actorId = CurrentUser.id();
            if (actorId == null || !assignmentRepository.existsByIdKeycloakUserIdAndGroupGroupId(actorId, groupId)) {
                throw new ResourceNotFoundException(ErrorCode.GROUP_NOT_FOUND, "Grupo " + groupId + " não encontrado.");
            }
        }

        Map<Long, Long> groupsOfDevice = new HashMap<>();
        if (CurrentUser.isAdmin()) {
            for (Object[] r : membershipRepository.countGroupsOfDevicesIn(group.getId())) {
                groupsOfDevice.put((Long) r[0], (Long) r[1]);
            }
        }
        return membershipRepository.findByGroupId(group.getId()).stream()
                .map(m -> GroupDeviceMemberDTO.from(m, CurrentUser.isAdmin()
                        ? (int) (groupsOfDevice.getOrDefault(m.getDevice().getId(), 1L) - 1) : null))
                .toList();
    }

    @Transactional(readOnly = true)
    public boolean checkDeviceMembership(String groupId, String deviceId) {
        requireAssigned(groupId);
        findGroupOrThrow(groupId);
        return membershipRepository.existsByDeviceDeviceIdAndGroupGroupId(deviceId, groupId);
    }

    // ── User assignment ───────────────────────────────────────────────────────

    @Auditable(action = AuditAction.USER_ASSIGNED_TO_GROUP, targetType = "GROUP", targetIdArg = 0)
    @Transactional
    public GroupMemberResponseDTO assignUser(String groupId, AssignUserRequest request) {
        requireOwnerOrAdmin(groupId);
        if (request.role() == GroupRole.OWNER && !CurrentUser.isAdmin()) {
            throw new SecurityException("Apenas administradores podem atribuir o papel OWNER.");
        }

        DeviceGroup group = findGroupOrThrow(groupId);

        UserGroupAssignment assignment = assignmentRepository
                .findByIdKeycloakUserIdAndGroupGroupId(request.keycloakUserId(), groupId)
                .orElseGet(() -> new UserGroupAssignment(
                        request.keycloakUserId(), group, request.role(), CurrentUser.id(), CurrentUser.username()));

        assignment.setRole(request.role());
        assignmentRepository.save(assignment);
        log.info("Usuário {} atribuído ao grupo {} com papel {}", request.keycloakUserId(), groupId, request.role());
        return GroupMemberResponseDTO.from(assignment);
    }

    @Auditable(action = AuditAction.USER_REMOVED_FROM_GROUP, targetType = "GROUP", targetIdArg = 0)
    @Transactional
    public void removeUser(String groupId, String keycloakUserId) {
        requireOwnerOrAdmin(groupId);

        UserGroupAssignment target = assignmentRepository
                .findByIdKeycloakUserIdAndGroupGroupId(keycloakUserId, groupId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.USER_NOT_FOUND,
                        "Usuário " + keycloakUserId + " não pertence ao grupo " + groupId + "."));

        if (target.getRole() == GroupRole.OWNER && !CurrentUser.isAdmin()) {
            throw new SecurityException("OWNER não pode remover outro OWNER. Contate o administrador.");
        }

        assignmentRepository.delete(target);
        log.info("Usuário {} removido do grupo {}", keycloakUserId, groupId);
    }

    @Auditable(action = AuditAction.USER_ASSIGNED_TO_GROUP, targetType = "GROUP", targetIdArg = 0)
    @Transactional
    public GroupMemberResponseDTO updateUserRole(String groupId, String keycloakUserId, UpdateGroupRoleRequest request) {
        requireOwnerOrAdmin(groupId);
        if (request.role() == GroupRole.OWNER && !CurrentUser.isAdmin()) {
            throw new SecurityException("Apenas administradores podem atribuir o papel OWNER.");
        }

        UserGroupAssignment assignment = assignmentRepository
                .findByIdKeycloakUserIdAndGroupGroupId(keycloakUserId, groupId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.USER_NOT_FOUND,
                        "Usuário " + keycloakUserId + " não pertence ao grupo " + groupId + "."));

        if (assignment.getRole() == GroupRole.OWNER && !CurrentUser.isAdmin()) {
            throw new SecurityException("OWNER não pode alterar o papel de outro OWNER.");
        }

        assignment.setRole(request.role());
        assignmentRepository.save(assignment);
        log.info("Papel do usuário {} no grupo {} atualizado para {}", keycloakUserId, groupId, request.role());
        return GroupMemberResponseDTO.from(assignment);
    }

    @Transactional(readOnly = true)
    public List<GroupMemberResponseDTO> listUsers(String groupId) {
        DeviceGroup group = findGroupOrThrow(groupId);

        if (!CurrentUser.isAdmin()) {
            String actorId = CurrentUser.id();
            if (actorId == null || !assignmentRepository.existsByIdKeycloakUserIdAndGroupGroupId(actorId, groupId)) {
                throw new ResourceNotFoundException(ErrorCode.GROUP_NOT_FOUND, "Grupo " + groupId + " não encontrado.");
            }
        }

        return assignmentRepository.findByGroupId(group.getId()).stream()
                .map(GroupMemberResponseDTO::from)
                .toList();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private DeviceGroup findGroupOrThrow(String groupId) {
        return groupRepository.findByGroupId(groupId)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.GROUP_NOT_FOUND, "Grupo " + groupId + " não encontrado."));
    }

    // A group the caller has no role in does not exist for them (404, not 403)
    private void requireAssigned(String groupId) {
        if (CurrentUser.isAdmin()) return;
        String actorId = CurrentUser.id();
        if (actorId == null || !assignmentRepository.existsByIdKeycloakUserIdAndGroupGroupId(actorId, groupId)) {
            throw new ResourceNotFoundException(ErrorCode.GROUP_NOT_FOUND, "Grupo " + groupId + " não encontrado.");
        }
    }

    private void requireOwnerOrAdmin(String groupId) {
        if (CurrentUser.isAdmin()) return;
        requireAssigned(groupId);
        String actorId = CurrentUser.id();
        if (actorId == null) throw new SecurityException("Não autenticado.");
        boolean isOwner = assignmentRepository
                .findByIdKeycloakUserIdAndGroupGroupId(actorId, groupId)
                .map(a -> a.getRole() == GroupRole.OWNER)
                .orElse(false);
        if (!isOwner) throw new SecurityException("Apenas o OWNER do grupo ou um administrador pode executar esta operação.");
    }

    private void requireMemberOrAbove(String groupId) {
        if (CurrentUser.isAdmin()) return;
        requireAssigned(groupId);
        String actorId = CurrentUser.id();
        if (actorId == null) throw new SecurityException("Não autenticado.");
        boolean hasMemberOrAbove = assignmentRepository
                .findByIdKeycloakUserIdAndGroupGroupId(actorId, groupId)
                .map(a -> a.getRole() == GroupRole.MEMBER || a.getRole() == GroupRole.OWNER)
                .orElse(false);
        if (!hasMemberOrAbove) throw new SecurityException("Apenas MEMBER, OWNER ou administrador pode executar esta operação.");
    }

}
