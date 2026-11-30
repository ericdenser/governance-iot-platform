package com.eric.governanceApi.governanceApi.firmware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;

import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.firmware.dto.CreateFirmwareRequestDTO;
import com.eric.governanceApi.governanceApi.firmware.dto.UploadVersionRequestDTO;
import com.eric.governanceApi.governanceApi.firmware.dto.FirmwareResponseDTO;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareRepository;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareService;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// Creating, versioning, retiring and deleting firmware, and who may do each thing
class FirmwareCatalogFlowTest extends FlowTest {

    @Autowired FirmwareService firmwareService;
    @Autowired FirmwareRepository firmwares;
    @Autowired FirmwareVersionRepository versions;

    private static MockMultipartFile espImage(String name) {
        byte[] bytes = new byte[40_000];
        bytes[0] = (byte) 0xE9;
        bytes[12] = 9;   // chip id: ESP32-S3
        return new MockMultipartFile("file", name, "application/octet-stream", bytes);
    }

    private static MockMultipartFile script() {
        return new MockMultipartFile("file", "collector.py", "text/plain",
            "#!/usr/bin/env python3\nprint('{}')\n".getBytes());
    }

    private static CreateFirmwareRequestDTO request(String name, boolean provisioning, String groupId, String chip) {
        return new CreateFirmwareRequestDTO(name, "description", "1.0", provisioning, groupId, false, null, null, chip);
    }

    private static UploadVersionRequestDTO newVersion(String version) {
        return new UploadVersionRequestDTO(version, "notes", false, null, null);
    }

    private FirmwareVersion reloaded(FirmwareVersion v) {
        return versions.findByFirmwareVersionId(v.getFirmwareVersionId()).orElseThrow();
    }

    @Test
    void creatingStoresTheBinaryAndTheFirstVersionAsStaged() throws Exception {
        FirmwareResponseDTO created = firmwareService.createFirmware(espImage("app.bin"),
            request("app", false, null, "ESP32_S3"));
        sync();

        assertEquals("1.0", created.latestVersion().version());
        assertEquals(FirmwareStatus.STAGED, created.latestVersion().status());
        assertEquals("ESP32_S3", created.targetChip());
        verify(storage).store(any(), any(), eq(40_000L));
        assertEquals(1, firmwares.findByFirmwareId(created.firmwareId()).orElseThrow().getVersions().size());
    }

    @Test
    void theFileMustMatchTheHardware() {
        assertThrows(IllegalArgumentException.class,
            () -> firmwareService.createFirmware(script(), request("a", false, null, "ESP32_S3")));
        assertThrows(IllegalArgumentException.class,
            () -> firmwareService.createFirmware(espImage("app.bin"), request("b", false, null, "LINUX_ARM64")));
        verify(storage, never()).store(any(), any(), anyLong());
    }

    @Test
    void anImageBuiltForAnotherEspChipIsRefused() {
        byte[] classicEsp32 = new byte[40_000];
        classicEsp32[0] = (byte) 0xE9;   // chip id 0: classic ESP32
        MockMultipartFile file = new MockMultipartFile("file", "app.bin", "application/octet-stream", classicEsp32);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> firmwareService.createFirmware(file, request("app", false, null, "ESP32_S3")));
        assertTrue(e.getMessage().contains("ESP32-S3"));
    }

    @Test
    void anExecutableForAnotherArchitectureIsRefused() {
        byte[] x86 = new byte[64];
        x86[0] = 0x7F; x86[1] = 'E'; x86[2] = 'L'; x86[3] = 'F'; x86[4] = 2; x86[5] = 1; x86[18] = 62;
        MockMultipartFile file = new MockMultipartFile("file", "gov-linux", "application/octet-stream", x86);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> firmwareService.createFirmware(file, request("agent", false, null, "LINUX_ARM64")));
        assertTrue(e.getMessage().contains("x86_64"));
    }

    @Test
    void aLinuxFirmwareAcceptsAScript() throws Exception {
        FirmwareResponseDTO created = firmwareService.createFirmware(script(),
            request("collector", false, null, "LINUX_ARM64"));

        assertEquals("LINUX_ARM64", created.targetChip());
    }

    @Test
    void twoFirmwaresCannotShareANameInTheSameScope() throws Exception {
        firmwareService.createFirmware(espImage("app.bin"), request("app", false, null, "ESP32_S3"));

        assertThrows(ConflictException.class,
            () -> firmwareService.createFirmware(espImage("app.bin"), request("app", false, null, "ESP32_S3")));
    }

    @Test
    void theSameNameIsAllowedOnDifferentHardware() throws Exception {
        firmwareService.createFirmware(espImage("prov.bin"), request("provisioning", true, null, "ESP32_S3"));

        FirmwareResponseDTO linux = firmwareService.createFirmware(script(),
            request("provisioning", true, null, "LINUX_ARM64"));

        assertEquals("LINUX_ARM64", linux.targetChip());
        assertThrows(ConflictException.class,
            () -> firmwareService.createFirmware(script(), request("provisioning", true, null, "LINUX_ARM64")));
    }

    @Test
    void thereIsOnlyOneProvisioningFirmwarePerHardware() throws Exception {
        firmwareService.createFirmware(espImage("prov.bin"), request("prov-esp32", true, null, "ESP32_S3"));

        assertThrows(ConflictException.class,
            () -> firmwareService.createFirmware(espImage("prov.bin"), request("prov-2", true, null, "ESP32_S3")));
        firmwareService.createFirmware(espImage("prov.bin"), request("prov-esp8266", true, null, "ESP8266"));
    }

    @Test
    void choosingAnotherProvisioningFirmwareUnmarksThePreviousOne() {
        Firmware current = firmware("prov-old", "ESP32_S3", null);
        current.setProvisioningFirmware(true);
        version(current, "1.0", FirmwareStatus.DEPLOYED);
        Firmware next = firmware("prov-new", "ESP32_S3", null);
        version(next, "1.0", FirmwareStatus.STAGED);
        sync();

        firmwareService.setProvisioningFirmware(next.getFirmwareId());
        sync();

        assertFalse(firmwares.findByFirmwareId(current.getFirmwareId()).orElseThrow().isProvisioningFirmware());
        assertTrue(firmwares.findByFirmwareId(next.getFirmwareId()).orElseThrow().isProvisioningFirmware());
    }

    @Test
    void aGroupFirmwareOrADeprecatedOneCannotBecomeProvisioning() {
        DeviceGroup team = group("team");
        Firmware teamFw = firmware("team-app", "ESP32_S3", team.getGroupId());
        version(teamFw, "1.0", FirmwareStatus.STAGED);
        Firmware retired = firmware("retired", "ESP32_S3", null);
        version(retired, "1.0", FirmwareStatus.DEPRECATED);
        sync();

        assertThrows(IllegalArgumentException.class, () -> firmwareService.setProvisioningFirmware(teamFw.getFirmwareId()));
        assertThrows(IllegalArgumentException.class, () -> firmwareService.setProvisioningFirmware(retired.getFirmwareId()));
    }

    @Test
    void aVersionNumberCannotBeUploadedTwice() throws Exception {
        Firmware fw = firmware("app", "ESP32_S3", null);
        version(fw, "1.0", FirmwareStatus.STAGED);
        sync();

        firmwareService.uploadNewVersion(fw.getFirmwareId(), espImage("v2.bin"), newVersion("2.0"));
        assertThrows(ConflictException.class,
            () -> firmwareService.uploadNewVersion(fw.getFirmwareId(), espImage("v2.bin"), newVersion("2.0")));
    }

    @Test
    void deepSleepNeedsAnIntervalOfAtLeastThirtySeconds() {
        CreateFirmwareRequestDTO sleepy = new CreateFirmwareRequestDTO("sleepy", null, "1.0", false, null,
            true, 10, null, "ESP32_S3");

        assertThrows(IllegalArgumentException.class, () -> firmwareService.createFirmware(espImage("s.bin"), sleepy));
    }

    @Test
    void reactivatingReturnsToTheStatusTheDeployCountImplies() {
        Firmware fw = firmware("app", "ESP32_S3", null);
        FirmwareVersion unused = version(fw, "1.0", FirmwareStatus.DEPRECATED);
        FirmwareVersion inUse = version(fw, "2.0", FirmwareStatus.DEPRECATED);
        inUse.setDeployCount(2);
        sync();

        firmwareService.reactivateVersion(unused.getFirmwareVersionId());
        firmwareService.reactivateVersion(inUse.getFirmwareVersionId());
        sync();

        assertEquals(FirmwareStatus.STAGED, reloaded(unused).getStatus());
        assertEquals(FirmwareStatus.DEPLOYED, reloaded(inUse).getStatus());
        assertTrue(reloaded(inUse).isReactivated());
    }

    @Test
    void aVersionIsOnlyDeletedWhenDeprecatedAndUnused() {
        Firmware fw = firmware("app", "ESP32_S3", null);
        FirmwareVersion active = version(fw, "1.0", FirmwareStatus.STAGED);
        FirmwareVersion inUse = version(fw, "2.0", FirmwareStatus.DEPRECATED);
        FirmwareVersion free = version(fw, "3.0", FirmwareStatus.DEPRECATED);
        device("d", DeviceStatus.ACTIVE, "ESP32_S3", inUse);
        sync();

        assertThrows(ConflictException.class, () -> firmwareService.deleteVersion(active.getFirmwareVersionId()));
        assertThrows(ConflictException.class, () -> firmwareService.deleteVersion(inUse.getFirmwareVersionId()));
        verify(storage, never()).delete(any());

        firmwareService.deleteVersion(free.getFirmwareVersionId());
        sync();

        verify(storage).delete(free.getFilename());
        assertTrue(versions.findByFirmwareVersionId(free.getFirmwareVersionId()).isEmpty());
    }

    @Test
    void aFirmwareIsOnlyDeletedWhenEveryVersionIsDeprecated() {
        Firmware fw = firmware("app", "ESP32_S3", null);
        FirmwareVersion v1 = version(fw, "1.0", FirmwareStatus.DEPRECATED);
        FirmwareVersion v2 = version(fw, "2.0", FirmwareStatus.STAGED);
        sync();

        assertThrows(ConflictException.class, () -> firmwareService.deleteFirmware(fw.getFirmwareId()));

        firmwareService.deprecateVersion(v2.getFirmwareVersionId());
        sync();
        firmwareService.deleteFirmware(fw.getFirmwareId());
        sync();

        assertTrue(firmwares.findByFirmwareId(fw.getFirmwareId()).isEmpty());
        verify(storage).delete(v1.getFilename());
        verify(storage).delete(v2.getFilename());
    }

    @Test
    void usersSeePlatformFirmwareAndTheFirmwareOfTheirGroupsOnly() {
        DeviceGroup team = group("team");
        DeviceGroup other = group("other");
        version(firmware("platform", "ESP32_S3", null), "1.0", FirmwareStatus.STAGED);
        version(firmware("team-app", "ESP32_S3", team.getGroupId()), "1.0", FirmwareStatus.STAGED);
        Firmware hidden = firmware("other-app", "ESP32_S3", other.getGroupId());
        version(hidden, "1.0", FirmwareStatus.STAGED);
        assign("viewer-1", team, GroupRole.VIEWER);
        sync();

        TestAuth.user("viewer-1");
        List<String> visible = firmwareService.listFirmware().stream().map(FirmwareResponseDTO::firmwareName).sorted().toList();

        assertEquals(List.of("platform", "team-app"), visible);
        assertThrows(ResourceNotFoundException.class, () -> firmwareService.getByFirmwareId(hidden.getFirmwareId()));
    }

    @Test
    void aViewerCannotManageAndOnlyAnOwnerDeletesGroupFirmware() {
        DeviceGroup team = group("team");
        Firmware fw = firmware("team-app", "ESP32_S3", team.getGroupId());
        FirmwareVersion v = version(fw, "1.0", FirmwareStatus.STAGED);
        assign("viewer-1", team, GroupRole.VIEWER);
        assign("member-1", team, GroupRole.MEMBER);
        assign("owner-1", team, GroupRole.OWNER);
        sync();

        TestAuth.user("viewer-1");
        assertThrows(SecurityException.class, () -> firmwareService.deprecateVersion(v.getFirmwareVersionId()));

        TestAuth.user("member-1");
        firmwareService.deprecateVersion(v.getFirmwareVersionId());
        assertThrows(SecurityException.class, () -> firmwareService.deleteVersion(v.getFirmwareVersionId()));

        TestAuth.user("owner-1");
        firmwareService.deleteVersion(v.getFirmwareVersionId());
    }

    @Test
    void aUserCreatesFirmwareOnlyInsideAGroupTheyManage() throws Exception {
        DeviceGroup team = group("team");
        assign("member-1", team, GroupRole.MEMBER);
        assign("viewer-1", team, GroupRole.VIEWER);
        sync();

        TestAuth.user("member-1");
        assertThrows(IllegalArgumentException.class,
            () -> firmwareService.createFirmware(espImage("a.bin"), request("no-group", false, null, "ESP32_S3")));
        assertThrows(SecurityException.class,
            () -> firmwareService.createFirmware(espImage("a.bin"), request("prov", true, null, "ESP32_S3")));
        firmwareService.createFirmware(espImage("a.bin"), request("mine", false, team.getGroupId(), "ESP32_S3"));

        TestAuth.user("viewer-1");
        assertThrows(SecurityException.class,
            () -> firmwareService.createFirmware(espImage("a.bin"), request("theirs", false, team.getGroupId(), "ESP32_S3")));
    }
}
