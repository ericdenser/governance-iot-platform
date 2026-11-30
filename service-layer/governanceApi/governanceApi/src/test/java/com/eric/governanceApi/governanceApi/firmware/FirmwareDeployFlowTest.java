package com.eric.governanceApi.governanceApi.firmware;

import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;

import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.command.dto.AgentBroadcastResultDTO;
import com.eric.governanceApi.governanceApi.command.dto.CommandResultResponseDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.command.service.UpdateDeployment;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// Who receives an update and who is skipped, and what is recorded for each one
class FirmwareDeployFlowTest extends FlowTest {

    @Autowired UpdateDeployment deployment;
    @Autowired DeviceRepository devices;
    @Autowired CommandRecordRepository records;
    @Autowired HardwareProfiles hardwareProfiles;

    private Firmware fw;
    private FirmwareVersion v1;
    private FirmwareVersion v2;

    @BeforeEach
    void anEsp32FirmwareWithTwoVersions() {
        fw = firmware("app", "ESP32_S3", null);
        v1 = version(fw, "1.0", FirmwareStatus.DEPLOYED);
        v2 = version(fw, "2.0", FirmwareStatus.STAGED);
    }

    private CommandResultResponseDTO deployV2To(Device... targets) throws Exception {
        sync();
        CommandResultResponseDTO result = deployment.deploy(v2.getFirmwareVersionId(),
            List.of(targets).stream().map(Device::getDeviceId).toList());
        sync();
        return result;
    }

    private Device reloaded(Device device) {
        return devices.findByDeviceId(device.getDeviceId()).orElseThrow();
    }

    private CommandRecord onlyCommandOf(Device device) {
        List<CommandRecord> all = records.findAll().stream()
            .filter(r -> r.getTargetDevice().getDeviceId().equals(device.getDeviceId())).toList();
        assertEquals(1, all.size());
        return all.get(0);
    }

    @Test
    void publishesToAnActiveDeviceOfTheSameHardware() throws Exception {
        Device target = device("ok", DeviceStatus.ACTIVE, "ESP32_S3", v1);

        CommandResultResponseDTO result = deployV2To(target);

        assertEquals(List.of(target.getDeviceId()), result.publishedTo());
        assertTrue(result.skipped().isEmpty());
        assertEquals(DeviceStatus.COMMAND_PENDING, reloaded(target).getStatus());
        assertEquals(CommandStatus.PENDING, onlyCommandOf(target).getStatus());
    }

    @Test
    void thePayloadCarriesVersionShaAndDownloadAddress() throws Exception {
        Device target = device("ok", DeviceStatus.ACTIVE, "ESP32_S3", v1);

        deployV2To(target);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(agent).broadcastCommands(any(), payload.capture(), any());
        assertEquals("2.0", payload.getValue().get("version"));
        assertEquals("sha-app-2.0", payload.getValue().get("versionSHA"));
        assertEquals("http://storage/firmware.bin", payload.getValue().get("url"));
        assertEquals(false, payload.getValue().get("force"));
    }

    @Test
    void skipsEveryDeviceThatCannotTakeTheUpdateAndSaysWhy() throws Exception {
        Device otherHardware = device("esp8266", DeviceStatus.ACTIVE, "ESP8266", null);
        Device busy = device("busy", DeviceStatus.COMMAND_PENDING, "ESP32_S3", v1);
        Device revoked = device("revoked", DeviceStatus.REVOKED, "ESP32_S3", v1);
        Device alreadyThere = device("same", DeviceStatus.ACTIVE, "ESP32_S3", v2);

        CommandResultResponseDTO result = deployV2To(otherHardware, busy, revoked, alreadyThere);

        assertEquals(4, result.skipped().size());
        assertTrue(result.publishedTo().isEmpty());
        verify(agent, never()).broadcastCommands(any(), any(), any());
        assertEquals("Firmware para ESP32_S3, device é ESP8266.", onlyCommandOf(otherHardware).getErrorMessage());
        assertEquals("Já existe um comando pendente em execução.", onlyCommandOf(busy).getErrorMessage());
        assertEquals("Device não está ACTIVE (status=REVOKED).", onlyCommandOf(revoked).getErrorMessage());
        assertEquals("Já está na versão v2.0.", onlyCommandOf(alreadyThere).getErrorMessage());
        assertEquals(CommandStatus.SKIPPED, onlyCommandOf(busy).getStatus());
        assertEquals(DeviceStatus.COMMAND_PENDING, reloaded(busy).getStatus());
        assertEquals(DeviceStatus.ACTIVE, reloaded(alreadyThere).getStatus());
    }

    @Test
    void hardwareWhoseProfileDoesNotAcceptUpdatesIsSkipped() throws Exception {
        hardwareProfiles.require("ESP32_S3").setCommands("REBOOT");
        Device target = device("no-ota", DeviceStatus.ACTIVE, "ESP32_S3", v1);

        CommandResultResponseDTO result = deployV2To(target);

        assertEquals(List.of(target.getDeviceId()), result.skipped());
        assertEquals("ESP32-S3 não aceita o comando UPDATE.", onlyCommandOf(target).getErrorMessage());
        assertEquals(DeviceStatus.ACTIVE, reloaded(target).getStatus());
    }

    @Test
    void anUnknownDeviceIsReportedAsSkippedWithoutStoppingTheOthers() throws Exception {
        Device target = device("ok", DeviceStatus.ACTIVE, "ESP32_S3", v1);
        sync();

        CommandResultResponseDTO result = deployment.deploy(v2.getFirmwareVersionId(),
            List.of("00000000-0000-0000-0000-000000000000", target.getDeviceId()));

        assertEquals(List.of("00000000-0000-0000-0000-000000000000"), result.skipped());
        assertEquals(List.of(target.getDeviceId()), result.publishedTo());
    }

    private void brokerRefusesEverything() {
        when(agent.broadcastCommands(any(), any(), any())).thenAnswer(call ->
            new AgentBroadcastResultDTO(List.of(), call.getArgument(2)));
    }

    @Test
    void whenTheBrokerPublishFailsTheDeviceIsFreedAgain() throws Exception {
        Device target = device("ok", DeviceStatus.ACTIVE, "ESP32_S3", v1);
        brokerRefusesEverything();

        CommandResultResponseDTO result = deployV2To(target);

        assertEquals(List.of(target.getDeviceId()), result.failed());
        assertEquals(DeviceStatus.ACTIVE, reloaded(target).getStatus());
        assertNull(reloaded(target).getAttemptedFirmwareVersion());
    }

    @Test
    void whenTheBrokerPublishFailsTheCommandIsRecordedAsPublishFailed() throws Exception {
        Device target = device("ok", DeviceStatus.ACTIVE, "ESP32_S3", v1);
        brokerRefusesEverything();

        deployV2To(target);

        assertEquals(CommandStatus.PUBLISH_FAILED, onlyCommandOf(target).getStatus());
    }

    @Test
    void aDeprecatedOrCorruptedVersionIsNeverDeployed() {
        Device target = device("ok", DeviceStatus.ACTIVE, "ESP32_S3", v1);

        v2.setStatus(FirmwareStatus.DEPRECATED);
        assertThrows(IllegalArgumentException.class, () -> deployV2To(target));

        version(fw, "3.0", FirmwareStatus.CORRUPTED);
        sync();
        String corruptedId = fw.getVersions().get(2).getFirmwareVersionId();
        assertThrows(ConflictException.class,
            () -> deployment.deploy(corruptedId, List.of(target.getDeviceId())));
        verify(agent, never()).broadcastCommands(any(), any(), any());
    }

    @Test
    void aReactivatedVersionIsSentWithForceSoTheDeviceAcceptsItAgain() throws Exception {
        Device target = device("ok", DeviceStatus.ACTIVE, "ESP32_S3", v1);
        v2.setReactivated(true);

        deployV2To(target);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(agent).broadcastCommands(any(), payload.capture(), any());
        assertEquals(true, payload.getValue().get("force"));
    }

    @Test
    void aUserOnlyDeploysFirmwareOfAGroupTheyBelongTo() {
        DeviceGroup team = group("team");
        DeviceGroup other = group("other");
        Firmware teamFw = firmware("team-app", "ESP32_S3", team.getGroupId());
        FirmwareVersion teamVersion = version(teamFw, "1.0", FirmwareStatus.STAGED);
        assign("member-1", team, GroupRole.VIEWER);
        assign("outsider-1", other, GroupRole.OWNER);
        Device target = device("ok", DeviceStatus.ACTIVE, "ESP32_S3", null);
        sync();

        TestAuth.user("outsider-1");
        assertThrows(ResourceNotFoundException.class,
            () -> deployment.deploy(teamVersion.getFirmwareVersionId(), List.of(target.getDeviceId())));
    }
}
