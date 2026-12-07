package com.eric.governanceApi.governanceApi.group;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.dto.AssignUserRequest;
import com.eric.governanceApi.governanceApi.group.dto.CreateGroupRequest;
import com.eric.governanceApi.governanceApi.group.dto.UpdateGroupRoleRequest;
import com.eric.governanceApi.governanceApi.group.dto.DeviceGroupResponseDTO;
import com.eric.governanceApi.governanceApi.group.repository.DeviceGroupRepository;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.group.service.GroupService;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// Groups, their devices and their people: what each role may do
class GroupFlowTest extends FlowTest {

    @Autowired GroupService groups;
    @Autowired DeviceGroupRepository groupRepository;
    @Autowired DeviceRepository devices;

    private Device someDevice(String name) {
        return device(name, DeviceStatus.ACTIVE, "ESP32_S3", null);
    }

    @Test
    void groupNamesAreUnique() {
        groups.createGroup(new CreateGroupRequest("lab", "first"));

        assertThrows(ConflictException.class, () -> groups.createGroup(new CreateGroupRequest("lab", "second")));
    }

    @Test
    void aDeviceJoinsAGroupOnceAndCanLeave() {
        DeviceGroup lab = group("lab");
        Device device = someDevice("a");
        sync();

        groups.addDevice(lab.getGroupId(), device.getDeviceId());
        sync();
        assertTrue(groups.checkDeviceMembership(lab.getGroupId(), device.getDeviceId()));
        assertThrows(ConflictException.class, () -> groups.addDevice(lab.getGroupId(), device.getDeviceId()));

        groups.removeDevice(lab.getGroupId(), device.getDeviceId());
        sync();
        assertFalse(groups.checkDeviceMembership(lab.getGroupId(), device.getDeviceId()));
    }

    @Test
    void deletingAGroupKeepsItsDevices() {
        DeviceGroup lab = group("lab");
        Device device = someDevice("a");
        join(device, lab);
        assign("member-1", lab, GroupRole.MEMBER);
        sync();

        groups.deleteGroup(lab.getGroupId());
        sync();

        assertTrue(groupRepository.findByGroupId(lab.getGroupId()).isEmpty());
        assertTrue(devices.findByDeviceId(device.getDeviceId()).isPresent());
    }

    @Test
    void membersManageDevicesButViewersDoNot() {
        DeviceGroup lab = group("lab");
        DeviceGroup field = group("field");
        Device device = someDevice("a");
        join(device, field);
        assign("member-1", lab, GroupRole.MEMBER);
        assign("member-1", field, GroupRole.VIEWER);
        assign("viewer-1", lab, GroupRole.VIEWER);
        assign("viewer-1", field, GroupRole.VIEWER);
        sync();

        TestAuth.user("viewer-1");
        assertThrows(SecurityException.class, () -> groups.addDevice(lab.getGroupId(), device.getDeviceId()));

        TestAuth.user("member-1");
        groups.addDevice(lab.getGroupId(), device.getDeviceId());
    }

    @Test
    void onlyOwnersAndAdminsManagePeople() {
        DeviceGroup lab = group("lab");
        assign("owner-1", lab, GroupRole.OWNER);
        assign("member-1", lab, GroupRole.MEMBER);
        sync();

        TestAuth.user("member-1");
        assertThrows(SecurityException.class,
            () -> groups.assignUser(lab.getGroupId(), new AssignUserRequest("new-1", GroupRole.VIEWER)));

        TestAuth.user("owner-1");
        assertEquals(GroupRole.VIEWER,
            groups.assignUser(lab.getGroupId(), new AssignUserRequest("new-1", GroupRole.VIEWER)).role());
    }

    @Test
    void onlyAnAdminCreatesChangesOrRemovesAnOwner() {
        DeviceGroup lab = group("lab");
        assign("owner-1", lab, GroupRole.OWNER);
        assign("owner-2", lab, GroupRole.OWNER);
        assign("member-1", lab, GroupRole.MEMBER);
        sync();

        TestAuth.user("owner-1");
        assertThrows(SecurityException.class,
            () -> groups.assignUser(lab.getGroupId(), new AssignUserRequest("new-1", GroupRole.OWNER)));
        assertThrows(SecurityException.class,
            () -> groups.updateUserRole(lab.getGroupId(), "member-1", new UpdateGroupRoleRequest(GroupRole.OWNER)));
        assertThrows(SecurityException.class,
            () -> groups.updateUserRole(lab.getGroupId(), "owner-2", new UpdateGroupRoleRequest(GroupRole.MEMBER)));
        assertThrows(SecurityException.class, () -> groups.removeUser(lab.getGroupId(), "owner-2"));

        TestAuth.admin("admin-1");
        groups.removeUser(lab.getGroupId(), "owner-2");
    }

    @Test
    void assigningAgainChangesTheRoleInsteadOfDuplicating() {
        DeviceGroup lab = group("lab");
        sync();

        groups.assignUser(lab.getGroupId(), new AssignUserRequest("user-1", GroupRole.VIEWER));
        groups.assignUser(lab.getGroupId(), new AssignUserRequest("user-1", GroupRole.MEMBER));
        sync();

        assertEquals(1, groups.listUsers(lab.getGroupId()).size());
        assertEquals(GroupRole.MEMBER, groups.listUsers(lab.getGroupId()).get(0).role());
    }

    @Test
    void aUserListsOnlyTheirGroupsEvenWhenAskingForAll() {
        DeviceGroup mine = group("mine");
        group("other");
        assign("member-1", mine, GroupRole.MEMBER);
        sync();
        TestAuth.user("member-1");

        List<DeviceGroupResponseDTO> onlyMine = groups.listGroups(false);
        assertEquals(List.of("mine"), onlyMine.stream().map(DeviceGroupResponseDTO::name).toList());
        assertEquals(GroupRole.MEMBER, onlyMine.get(0).myRole());

        // other farms' groups stay invisible, even by name
        assertEquals(List.of("mine"), groups.listGroups(true).stream().map(DeviceGroupResponseDTO::name).toList());
    }

    @Test
    void aGroupIsInvisibleToWhoIsNotInIt() {
        DeviceGroup lab = group("lab");
        sync();
        TestAuth.user("stranger-1");

        assertThrows(ResourceNotFoundException.class, () -> groups.listDevicesInGroup(lab.getGroupId()));
        assertThrows(ResourceNotFoundException.class, () -> groups.listUsers(lab.getGroupId()));
    }

    @Test
    void adminSeesWhenADeviceAlsoBelongsToOtherGroups() {
        DeviceGroup farm1 = group("farm1");
        DeviceGroup farm2 = group("farm2");
        Device shared = someDevice("shared");
        Device alone = someDevice("alone");
        join(shared, farm1);
        join(shared, farm2);
        join(alone, farm1);
        sync();

        var listed = groups.listDevicesInGroup(farm1.getGroupId());

        assertEquals(1, listed.stream().filter(d -> d.deviceId().equals(shared.getDeviceId())).findFirst().orElseThrow().otherGroupCount());
        assertEquals(0, listed.stream().filter(d -> d.deviceId().equals(alone.getDeviceId())).findFirst().orElseThrow().otherGroupCount());
    }

    @Test
    void nonAdminDoesNotLearnAboutOtherGroups() {
        DeviceGroup farm1 = group("farm1");
        DeviceGroup farm2 = group("farm2");
        Device shared = someDevice("shared");
        join(shared, farm1);
        join(shared, farm2);
        assign("viewer-1", farm1, GroupRole.VIEWER);
        sync();
        TestAuth.user("viewer-1");

        assertNull(groups.listDevicesInGroup(farm1.getGroupId()).get(0).otherGroupCount());
    }
}
