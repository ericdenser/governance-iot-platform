package com.eric.governanceApi.governanceApi.isolation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import com.eric.governanceApi.governanceApi.device.dto.RegisterDeviceRequest;
import com.eric.governanceApi.governanceApi.device.dto.DeviceSummaryDTO;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.service.DeviceErrors;
import com.eric.governanceApi.governanceApi.event.domain.EventRegistry;
import com.eric.governanceApi.governanceApi.firmware.domain.DeployableVersionProjection;
import com.eric.governanceApi.governanceApi.firmware.dto.FirmwareResponseDTO;
import com.eric.governanceApi.governanceApi.group.dto.AssignUserRequest;
import com.eric.governanceApi.governanceApi.group.dto.UpdateGroupRoleRequest;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfileService;
import com.eric.governanceApi.governanceApi.sensor.service.SensorService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.eric.governanceApi.governanceApi.command.dto.CommandRequest;
import com.eric.governanceApi.governanceApi.command.repository.CommandBatchRepository;
import com.eric.governanceApi.governanceApi.command.service.CommandHistory;
import com.eric.governanceApi.governanceApi.command.service.CommandsService;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.device.service.DeviceProvisioningService;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.firmware.dto.UploadVersionRequestDTO;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareService;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.device.service.DeviceService;
import com.eric.governanceApi.governanceApi.event.service.DeviceEvents;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.group.dto.DeviceGroupResponseDTO;
import com.eric.governanceApi.governanceApi.group.repository.DeviceGroupMembershipRepository;
import com.eric.governanceApi.governanceApi.group.service.GroupService;
import com.eric.governanceApi.governanceApi.live.service.HotStateService;
import com.eric.governanceApi.governanceApi.live.service.HotStateService.LiveState;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// Farm 1 against farm 2 on every govApi route open to ROLE_USER: outside your farm it does not exist
@Import({ DeviceService.class, CommandHistory.class, DeviceEvents.class })
class FarmIsolationFlowTest extends FlowTest {

    @MockitoBean HotStateService hotState;

    @Autowired GroupService groupService;
    @Autowired DeviceService deviceService;
    @Autowired DeviceGroupMembershipRepository memberships;
    @Autowired FirmwareService firmwareService;
    @Autowired DeviceProvisioningService provisioning;
    @Autowired DeviceRepository deviceRepository;
    @Autowired CommandsService commands;
    @Autowired CommandBatchRepository batches;
    @Autowired DeviceEvents deviceEvents;
    @Autowired DeviceErrors deviceErrors;
    @Autowired HardwareProfileService hardwareProfiles;
    @Autowired SensorService sensors;

    static final PageRequest PAGE = PageRequest.of(0, 50);

    // Every govApi route open to ROLE_USER, with the test that proves farm 2 cannot reach farm 1 through it
    static final Map<String, String> COVERAGE = Map.ofEntries(
        Map.entry("/devices GET", "devicesOfAnotherFarmAreInvisible"),
        Map.entry("/devices/* GET", "devicesOfAnotherFarmAreInvisible"),
        Map.entry("/devices/*/commands GET", "devicesOfAnotherFarmAreInvisible"),
        Map.entry("/devices/*/events GET", "devicesOfAnotherFarmAreInvisible"),
        Map.entry("/devices/*/errors GET", "devicesOfAnotherFarmAreInvisible"),
        Map.entry("/realtime/stream GET", "devicesOfAnotherFarmAreInvisible"),
        Map.entry("/events GET", "eventAndErrorSearchStayInsideTheFarm"),
        Map.entry("/error GET", "eventAndErrorSearchStayInsideTheFarm"),
        Map.entry("/error/** GET", "eventAndErrorSearchStayInsideTheFarm"),
        Map.entry("/commands GET", "commandsReachOnlyOwnDevices"),
        Map.entry("/commands POST", "commandsReachOnlyOwnDevices"),
        Map.entry("/commands/send POST", "commandsReachOnlyOwnDevices"),
        Map.entry("/commands/* GET", "anotherFarmsCommandBatchIsNotFound"),
        Map.entry("/firmware GET", "firmwareOfAnotherFarmIsInvisible"),
        Map.entry("/firmware/* GET", "firmwareOfAnotherFarmIsInvisible"),
        Map.entry("/firmware/deployable GET", "firmwareOfAnotherFarmIsInvisible"),
        Map.entry("/firmware/*/versions GET", "firmwareOfAnotherFarmIsInvisible"),
        Map.entry("/firmware/versions/* GET", "firmwareOfAnotherFarmIsInvisible"),
        Map.entry("/firmware/create POST", "firmwareCannotBeCreatedInAnotherFarm"),
        Map.entry("/firmware/*/upload POST", "anotherFarmsFirmwareMutationsAreNotFound"),
        Map.entry("/firmware/versions/* DELETE", "anotherFarmsFirmwareMutationsAreNotFound"),
        Map.entry("/firmware/versions/*/deprecate PATCH", "anotherFarmsFirmwareMutationsAreNotFound"),
        Map.entry("/firmware/versions/*/reactivate PATCH", "anotherFarmsFirmwareMutationsAreNotFound"),
        Map.entry("/firmware/versions/*/binary PUT", "anotherFarmsFirmwareMutationsAreNotFound"),
        Map.entry("/firmware/* DELETE", "anotherFarmsFirmwareMutationsAreNotFound"),
        Map.entry("/provisioning/pending GET", "provisioningStaysInsideTheFarm"),
        Map.entry("/provisioning/generate-package POST", "provisioningStaysInsideTheFarm"),
        Map.entry("/provisioning/*/pending DELETE", "anotherFarmsPendingDeviceIsNotFound"),
        Map.entry("/groups GET", "groupListWithAllShowsOnlyOwnGroups"),
        Map.entry("/groups/* GET", "anotherFarmsGroupIsNotFound"),
        Map.entry("/groups/*/devices GET", "anotherFarmsGroupContentsAreNotFound"),
        Map.entry("/groups/*/devices/*/membership GET", "membershipOfAnotherFarmsGroupIsNotFound"),
        Map.entry("/groups/*/devices/* PUT", "memberCannotPullAnotherFarmsDeviceIntoTheirGroup"),
        Map.entry("/groups/*/devices/* DELETE", "anotherFarmsGroupContentsAreNotFound"),
        Map.entry("/groups/*/users GET", "anotherFarmsGroupContentsAreNotFound"),
        Map.entry("/groups/*/users PUT", "anotherFarmsGroupContentsAreNotFound"),
        Map.entry("/groups/*/users/* PATCH", "anotherFarmsGroupContentsAreNotFound"),
        Map.entry("/groups/*/users/* DELETE", "anotherFarmsGroupContentsAreNotFound"),
        Map.entry("/hardware-profiles GET", "globalCatalogsAreTheSameForEveryFarm"),
        Map.entry("/hardware-profiles/* GET", "globalCatalogsAreTheSameForEveryFarm"),
        Map.entry("/sensors GET", "globalCatalogsAreTheSameForEveryFarm"),
        Map.entry("/sensors/** GET", "globalCatalogsAreTheSameForEveryFarm"));

    DeviceGroup farm1, farm2;
    Device d1, d2, pending1;
    Firmware fw1;
    FirmwareVersion v1, v1old;

    @BeforeEach
    void twoFarms() {
        when(hotState.getLiveBulk(any())).thenReturn(Map.of());
        when(hotState.getLive(any())).thenReturn(LiveState.empty());
        farm1 = group("farm1");
        farm2 = group("farm2");
        // Names a random UUID can never contain: the search matches name or id
        d1 = device("well-1", DeviceStatus.ACTIVE, "ESP32_S3", null);
        d2 = device("well-2", DeviceStatus.ACTIVE, "ESP32_S3", null);
        pending1 = device("p1", DeviceStatus.PENDING, "ESP32_S3", null);
        join(d1, farm1);
        join(d2, farm2);
        join(pending1, farm1);
        fw1 = firmware("farm1-fw", "ESP32_S3", farm1.getGroupId());
        v1 = version(fw1, "1.0", FirmwareStatus.STAGED);
        v1old = version(fw1, "0.9", FirmwareStatus.DEPRECATED);
        assign("ana", farm1, GroupRole.OWNER);
        assign("bia", farm1, GroupRole.MEMBER);
        assign("bob", farm2, GroupRole.OWNER);
        sync();
    }

    // ── groups ────────────────────────────────────────────────────────────────

    @Test
    void memberCannotPullAnotherFarmsDeviceIntoTheirGroup() {
        TestAuth.user("bia");
        assertThrows(ResourceNotFoundException.class, () -> groupService.addDevice(farm1.getGroupId(), d2.getDeviceId()));
        sync();
        assertFalse(memberships.existsByDeviceDeviceIdAndGroupGroupId(d2.getDeviceId(), farm1.getGroupId()));
    }

    @Test
    void groupListWithAllShowsOnlyOwnGroups() {
        TestAuth.user("bob");
        assertEquals(List.of(farm2.getGroupId()), groupService.listGroups(true).stream().map(DeviceGroupResponseDTO::groupId).toList());
        assertEquals(List.of(farm2.getGroupId()), groupService.listGroups(false).stream().map(DeviceGroupResponseDTO::groupId).toList());
    }

    @Test
    void anotherFarmsGroupIsNotFound() {
        TestAuth.user("bob");
        assertThrows(ResourceNotFoundException.class, () -> groupService.getGroup(farm1.getGroupId()));
        assertEquals("farm2", groupService.getGroup(farm2.getGroupId()).name());
    }

    @Test
    void membershipOfAnotherFarmsGroupIsNotFound() {
        TestAuth.user("bob");
        assertThrows(ResourceNotFoundException.class, () -> groupService.checkDeviceMembership(farm1.getGroupId(), d1.getDeviceId()));
    }

    // ── existence oracles: a foreign resource answers like a missing one ──────

    @Test
    void anotherFarmsFirmwareMutationsAreNotFound() {
        TestAuth.user("bob");
        String fw = fw1.getFirmwareId(), v = v1.getFirmwareVersionId(), old = v1old.getFirmwareVersionId();
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.uploadNewVersion(fw, null, new UploadVersionRequestDTO("2.0", null, false, null, null)));
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.deprecateVersion(v));
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.reactivateVersion(old));
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.reuploadBinary(v, null));
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.deleteVersion(old));
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.deleteFirmware(fw));
    }

    @Test
    void anotherFarmsPendingDeviceIsNotFound() {
        TestAuth.user("bob");
        assertThrows(ResourceNotFoundException.class, () -> provisioning.discardPending(pending1.getDeviceId()));
        sync();
        assertTrue(deviceRepository.findByDeviceId(pending1.getDeviceId()).isPresent());
    }

    @Test
    void anotherFarmsCommandBatchIsNotFound() throws Exception {
        TestAuth.user("ana");
        commands.execute(new CommandRequest(DeviceCommands.REBOOT, List.of(d1.getDeviceId()), null));
        sync();
        String batchId = batches.findAll().get(0).getBatchId();
        assertEquals(1, commands.getBatchRecords(batchId).size());

        TestAuth.user("bob");
        assertThrows(ResourceNotFoundException.class, () -> commands.getBatchRecords(batchId));
    }

    // ── routes that were already isolated: pinned so they stay that way ──────

    @Test
    void devicesOfAnotherFarmAreInvisible() {
        TestAuth.user("bob");
        String id = d1.getDeviceId();
        assertEquals(List.of("well-2"), deviceService.listAll(PAGE, null, null).map(DeviceSummaryDTO::name).getContent());
        assertEquals(List.of(), deviceService.listAll(PAGE, "well-1", null).getContent());
        assertThrows(ResourceNotFoundException.class, () -> deviceService.getDevice(id));
        assertThrows(ResourceNotFoundException.class, () -> deviceService.getCommands(id, PAGE));
        assertThrows(ResourceNotFoundException.class, () -> deviceService.getErrors(id, PAGE));
        assertThrows(ResourceNotFoundException.class, () -> deviceService.getEvents(id, PAGE));
        assertEquals(Set.of(d2.getDeviceId()), deviceService.getAccessibleDeviceIds());
        assertTrue(deviceService.listMapPositions().stream().noneMatch(p -> p.deviceId().equals(id)));
    }

    @Test
    void eventAndErrorSearchStayInsideTheFarm() {
        for (Device d : List.of(d1, d2)) {
            EventRegistry event = new EventRegistry();
            event.setEventName("DEVICE_HEALTH");
            event.setDevice(d);
            event.setOcurredAt(Instant.now());
            em.persist(event);
            ErrorRecord error = new ErrorRecord();
            error.setError(DeviceError.NVS_WRITE_FAIL);
            error.setDevice(d);
            em.persist(error);
        }
        sync();
        TestAuth.user("bob");
        assertEquals(List.of(d2.getDeviceId()), deviceEvents.search(null, null, null, null, PAGE).map(e -> e.deviceId()).getContent());
        assertEquals(List.of(d2.getDeviceId()), deviceErrors.search(null, null, null, null, null, PAGE).map(e -> e.deviceId()).getContent());
        assertEquals(0, deviceEvents.search(d1.getDeviceId(), null, null, null, PAGE).getTotalElements());
        assertEquals(0, deviceErrors.search("well-1", null, null, null, null, PAGE).getTotalElements());
    }

    @Test
    void commandsReachOnlyOwnDevices() throws Exception {
        TestAuth.user("ana");
        commands.execute(new CommandRequest(DeviceCommands.REBOOT, List.of(d1.getDeviceId()), null));
        sync();

        TestAuth.user("bob");
        assertEquals(0, commands.listBatches(PAGE).getTotalElements());
        assertThrows(SecurityException.class,
            () -> commands.execute(new CommandRequest(DeviceCommands.REBOOT, List.of(d1.getDeviceId()), null)));
        // mixed targets: the foreign one is dropped before anything is sent
        var result = commands.execute(new CommandRequest(DeviceCommands.REBOOT, List.of(d1.getDeviceId(), d2.getDeviceId()), null));
        assertEquals(List.of(d2.getDeviceId()), result.publishedTo());
    }

    @Test
    void firmwareOfAnotherFarmIsInvisible() {
        TestAuth.user("bob");
        assertTrue(firmwareService.listFirmware().stream().map(FirmwareResponseDTO::firmwareId).noneMatch(fw1.getFirmwareId()::equals));
        assertTrue(firmwareService.listDeployable().stream().map(DeployableVersionProjection::firmwareId).noneMatch(fw1.getFirmwareId()::equals));
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.getByFirmwareId(fw1.getFirmwareId()));
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.listVersions(fw1.getFirmwareId()));
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.getByVersionId(v1.getFirmwareVersionId()));
    }

    @Test
    void firmwareCannotBeCreatedInAnotherFarm() {
        TestAuth.user("bob");
        assertThrows(SecurityException.class, () -> firmwareService.createFirmware(null,
            new com.eric.governanceApi.governanceApi.firmware.dto.CreateFirmwareRequestDTO(
                "intruder", null, "1.0", false, farm1.getGroupId(), false, null, null, "ESP32_S3")));
    }

    @Test
    void provisioningStaysInsideTheFarm() {
        TestAuth.user("bob");
        assertTrue(provisioning.listPending().stream().noneMatch(p -> p.deviceId().equals(pending1.getDeviceId())));
        assertThrows(SecurityException.class,
            () -> provisioning.registerDevice(new RegisterDeviceRequest("intruder", farm1.getGroupId(), null)));
    }

    @Test
    void anotherFarmsGroupContentsAreNotFound() {
        TestAuth.user("bob");
        String g = farm1.getGroupId();
        assertThrows(ResourceNotFoundException.class, () -> groupService.listDevicesInGroup(g));
        assertThrows(ResourceNotFoundException.class, () -> groupService.listUsers(g));
        assertThrows(ResourceNotFoundException.class, () -> groupService.removeDevice(g, d1.getDeviceId()));
        assertThrows(ResourceNotFoundException.class,
            () -> groupService.assignUser(g, new AssignUserRequest("00000000-0000-0000-0000-0000000000b0", GroupRole.VIEWER)));
        assertThrows(ResourceNotFoundException.class, () -> groupService.updateUserRole(g, "bia", new UpdateGroupRoleRequest(GroupRole.VIEWER)));
        assertThrows(ResourceNotFoundException.class, () -> groupService.removeUser(g, "bia"));
        sync();
        assertTrue(memberships.existsByDeviceDeviceIdAndGroupGroupId(d1.getDeviceId(), g));
    }

    @Test
    void globalCatalogsAreTheSameForEveryFarm() {
        TestAuth.user("ana");
        var profiles = hardwareProfiles.list();
        var sensorList = sensors.listAll();
        TestAuth.user("bob");
        assertEquals(profiles, hardwareProfiles.list());
        assertEquals(sensorList, sensors.listAll());
    }

    // ── guard: a new route open to ROLE_USER fails here until it gets a cross-farm test ──

    @Test
    void everyUserRouteHasACrossFarmTest() throws Exception {
        JsonNode rules = new ObjectMapper().readTree(getClass().getResourceAsStream("/regras-acesso.json"));
        Set<String> userRoutes = new TreeSet<>();
        rules.properties().forEach(route -> route.getValue().properties().forEach(m -> {
            for (JsonNode role : m.getValue()) if (role.asText().equals("ROLE_USER")) userRoutes.add(route.getKey() + " " + m.getKey());
        }));
        Set<String> missing = new TreeSet<>(userRoutes);
        missing.removeAll(COVERAGE.keySet());
        assertEquals(Set.of(), missing, "routes open to ROLE_USER without a cross-farm test");
        for (String test : COVERAGE.values()) getClass().getDeclaredMethod(test);
    }
}
