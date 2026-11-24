package com.eric.governanceApi.governanceApi.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.device.domain.TargetChip;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.command.dto.CommandRequest;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;
import com.eric.governanceApi.governanceApi.command.service.CommandsService;
import com.eric.governanceApi.governanceApi.event.handler.DeviceCommandHandler;
import com.eric.governanceApi.governanceApi.event.handler.DeviceRollbackHandler;
import com.eric.governanceApi.governanceApi.event.handler.DeviceUpdatedHandler;
import com.eric.governanceApi.governanceApi.support.Events;
import com.eric.governanceApi.governanceApi.support.FlowTest;

// The whole road of an update: command sent, device answers, database ends in the right state
class OtaLifecycleFlowTest extends FlowTest {

    @Autowired CommandsService commands;
    @Autowired DeviceUpdatedHandler updated;
    @Autowired DeviceCommandHandler commandComplete;
    @Autowired DeviceRollbackHandler rollback;
    @Autowired DeviceRepository devices;
    @Autowired FirmwareVersionRepository versions;
    @Autowired CommandRecordRepository records;

    private String deviceId;
    private String v1Id;
    private String v2Id;

    @BeforeEach
    void aDeviceRunningVersionOne() {
        Firmware fw = firmware("app", TargetChip.ESP32_S3, null);
        FirmwareVersion v1 = version(fw, "1.0", FirmwareStatus.DEPLOYED);
        v1.setDeployCount(1);
        FirmwareVersion v2 = version(fw, "2.0", FirmwareStatus.STAGED);
        Device device = device("sensor-1", DeviceStatus.ACTIVE, TargetChip.ESP32_S3, v1);
        sync();
        deviceId = device.getDeviceId();
        v1Id = v1.getFirmwareVersionId();
        v2Id = v2.getFirmwareVersionId();
    }

    private void send(DeviceCommands command, Map<String, Object> params) throws Exception {
        commands.execute(new CommandRequest(command, List.of(deviceId), params));
        sync();
    }

    private Device device() {
        return devices.findByDeviceId(deviceId).orElseThrow();
    }

    private FirmwareVersion version(String versionId) {
        return versions.findByFirmwareVersionId(versionId).orElseThrow();
    }

    private CommandRecord lastCommand() {
        List<CommandRecord> all = records.findAll();
        return all.get(all.size() - 1);
    }

    @Test
    void sendingAnUpdateLeavesTheDeviceWaitingAndRemembersTheTarget() throws Exception {
        send(DeviceCommands.UPDATE, Map.of("versionId", v2Id));

        assertEquals(DeviceStatus.COMMAND_PENDING, device().getStatus());
        assertEquals(v2Id, device().getAttemptedFirmwareVersion().getFirmwareVersionId());
        assertEquals(v1Id, device().getFirmwareVersion().getFirmwareVersionId());
        assertEquals(CommandStatus.PENDING, lastCommand().getStatus());
        assertEquals(v2Id, lastCommand().getTargetVersionId());
    }

    @Test
    void aSuccessfulUpdateSwitchesTheVersionAndTheDeployCounts() throws Exception {
        send(DeviceCommands.UPDATE, Map.of("versionId", v2Id));

        updated.process(Events.withVersion("DEVICE_UPDATED", deviceId, "2.0"));
        sync();

        assertEquals(DeviceStatus.ACTIVE, device().getStatus());
        assertEquals(v2Id, device().getFirmwareVersion().getFirmwareVersionId());
        assertEquals(v1Id, device().getPreviousFirmwareVersion().getFirmwareVersionId());
        assertNull(device().getAttemptedFirmwareVersion());
        assertEquals(CommandStatus.COMPLETED_SUCCESS, lastCommand().getStatus());
        assertEquals(FirmwareStatus.DEPLOYED, version(v2Id).getStatus());
        assertEquals(1, version(v2Id).getDeployCount());
        assertEquals(FirmwareStatus.STAGED, version(v1Id).getStatus());
        assertEquals(0, version(v1Id).getDeployCount());
    }

    @Test
    void aCommandedRollbackBringsThePreviousVersionBack() throws Exception {
        send(DeviceCommands.UPDATE, Map.of("versionId", v2Id));
        updated.process(Events.withVersion("DEVICE_UPDATED", deviceId, "2.0"));
        sync();

        send(DeviceCommands.FIRMWARE_ROLLBACK, null);
        commandComplete.process(Events.withVersion("DEVICE_COMMAND_COMPLETE", deviceId, "1.0"));
        sync();

        assertEquals(DeviceStatus.ACTIVE, device().getStatus());
        assertEquals(v1Id, device().getFirmwareVersion().getFirmwareVersionId());
        assertNull(device().getPreviousFirmwareVersion());
        assertEquals(1, version(v1Id).getDeployCount());
        assertEquals(FirmwareStatus.DEPLOYED, version(v1Id).getStatus());
        assertEquals(0, version(v2Id).getDeployCount());
        assertEquals(FirmwareStatus.STAGED, version(v2Id).getStatus());
    }

    @Test
    void aRollbackDuringTheUpdateFailsTheCommandAndKeepsTheOldVersion() throws Exception {
        send(DeviceCommands.UPDATE, Map.of("versionId", v2Id));

        rollback.process(Events.withParams("DEVICE_FIRMWARE_ROLLBACK", deviceId, "1.0",
            Map.of("invalid_ver", "2.0", "invalid_sha", "sha-app-2.0", "reason", "sha_mismatch")));
        sync();

        assertEquals(DeviceStatus.ACTIVE, device().getStatus());
        assertEquals(v1Id, device().getFirmwareVersion().getFirmwareVersionId());
        assertNull(device().getAttemptedFirmwareVersion());
        assertEquals(CommandStatus.FAILED, lastCommand().getStatus());
        assertEquals(FirmwareStatus.STAGED, version(v2Id).getStatus());
    }

    @Test
    void aCrashLoopAfterTheUpdateRevertsTheDeviceAndDeprecatesTheVersion() throws Exception {
        send(DeviceCommands.UPDATE, Map.of("versionId", v2Id));
        updated.process(Events.withVersion("DEVICE_UPDATED", deviceId, "2.0"));
        sync();

        rollback.process(Events.withParams("DEVICE_FIRMWARE_ROLLBACK", deviceId, "1.0",
            Map.of("invalid_ver", "2.0", "invalid_sha", "sha-app-2.0", "reason", "crashCount:PANIC")));
        sync();

        assertEquals(v1Id, device().getFirmwareVersion().getFirmwareVersionId());
        assertEquals(FirmwareStatus.DEPRECATED, version(v2Id).getStatus());
        assertEquals(FirmwareStatus.DEPLOYED, version(v1Id).getStatus());
        assertEquals(1, version(v1Id).getDeployCount());
    }

    @Test
    void aRebootGoesAndComesBackWithoutTouchingTheVersion() throws Exception {
        send(DeviceCommands.REBOOT, Map.of("delay_ms", 1000));
        assertEquals(DeviceStatus.COMMAND_PENDING, device().getStatus());

        commandComplete.process(Events.withVersion("DEVICE_COMMAND_COMPLETE", deviceId, "1.0"));
        sync();

        assertEquals(DeviceStatus.ACTIVE, device().getStatus());
        assertEquals(v1Id, device().getFirmwareVersion().getFirmwareVersionId());
        assertEquals(CommandStatus.COMPLETED_SUCCESS, lastCommand().getStatus());
    }
}
