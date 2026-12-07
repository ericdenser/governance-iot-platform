package com.eric.governanceApi.governanceApi.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import com.eric.governanceApi.governanceApi.dataclient.client.CreatedServiceClient;
import com.eric.governanceApi.governanceApi.dataclient.dto.CreateDataClientRequest;
import com.eric.governanceApi.governanceApi.dataclient.service.DataClientService;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.device.service.DeviceRevokeService;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.group.dto.AssignUserRequest;
import com.eric.governanceApi.governanceApi.group.dto.UpdateGroupRoleRequest;
import com.eric.governanceApi.governanceApi.group.service.GroupService;
import com.eric.governanceApi.governanceApi.live.service.HotStateService;
import com.eric.governanceApi.governanceApi.shared.event.AccessChanged;
import com.eric.governanceApi.governanceApi.support.FlowTest;

// Every change that can grant or take away access announces it, so the Redis copy is rebuilt
@RecordApplicationEvents
@Import(DeviceRevokeService.class)
class AccessChangeEventsFlowTest extends FlowTest {

    @Autowired ApplicationEvents events;
    @Autowired GroupService groups;
    @Autowired DataClientService dataClients;
    @Autowired DeviceRevokeService revoker;
    @MockitoBean HotStateService hotState;

    private DeviceGroup farm;
    private Device device;

    @BeforeEach
    void farmWithOneDevice() {
        when(dataClientKeycloak.create(anyString())).thenAnswer(call ->
            new CreatedServiceClient(call.getArgument(0), "int-1", "sub-1", "s3cr3t"));
        farm = group("farm");
        device = device("d1", DeviceStatus.ACTIVE, "ESP32_S3", null);
        sync();
        events.clear();
    }

    private void assertAnnounced() {
        sync();
        assertTrue(events.stream(AccessChanged.class).findAny().isPresent(), "no AccessChanged published");
    }

    @Test
    void addDeviceToGroup() {
        groups.addDevice(farm.getGroupId(), device.getDeviceId());
        assertAnnounced();
    }

    @Test
    void removeDeviceFromGroup() {
        join(device, farm);
        sync();
        events.clear();
        groups.removeDevice(farm.getGroupId(), device.getDeviceId());
        assertAnnounced();
    }

    @Test
    void deleteGroup() {
        groups.deleteGroup(farm.getGroupId());
        assertAnnounced();
    }

    @Test
    void assignUser() {
        groups.assignUser(farm.getGroupId(), new AssignUserRequest("ana", GroupRole.VIEWER));
        assertAnnounced();
    }

    @Test
    void changeUserRole() {
        assign("ana", farm, GroupRole.VIEWER);
        sync();
        events.clear();
        groups.updateUserRole(farm.getGroupId(), "ana", new UpdateGroupRoleRequest(GroupRole.MEMBER));
        assertAnnounced();
    }

    @Test
    void removeUser() {
        assign("ana", farm, GroupRole.VIEWER);
        sync();
        events.clear();
        groups.removeUser(farm.getGroupId(), "ana");
        assertAnnounced();
    }

    @Test
    void createDataClient() {
        dataClients.create(new CreateDataClientRequest("Estação", List.of(farm.getGroupId())));
        assertAnnounced();
    }

    @Test
    void updateDataClientGroups() {
        DeviceGroup other = group("other");
        String clientId = dataClients.create(new CreateDataClientRequest("Estação", List.of(farm.getGroupId()))).client().clientId();
        sync();
        events.clear();
        dataClients.updateGroups(clientId, List.of(other.getGroupId()));
        assertAnnounced();
    }

    @Test
    void revokeDataClient() {
        String clientId = dataClients.create(new CreateDataClientRequest("Estação", List.of(farm.getGroupId()))).client().clientId();
        sync();
        events.clear();
        dataClients.revoke(clientId);
        assertAnnounced();
    }

    @Test
    void revokeDevice() throws Exception {
        revoker.revokeDevice(device.getDeviceId());
        assertAnnounced();
    }

    @Test
    void deleteDevice() {
        em.remove(em.find(Device.class, device.getId()));
        assertAnnounced();
    }

    @Test
    void renameRefreshesTheProjection() {
        Device d = em.find(Device.class, device.getId());
        d.setName("estacao-norte");
        assertAnnounced();
    }

    @Test
    void aDeviceStatusUpdateDoesNotPublish() {
        Device d = em.find(Device.class, device.getId());
        d.setStatus(DeviceStatus.COMMAND_PENDING);
        sync();
        assertEquals(0, events.stream(AccessChanged.class).count());
    }
}
