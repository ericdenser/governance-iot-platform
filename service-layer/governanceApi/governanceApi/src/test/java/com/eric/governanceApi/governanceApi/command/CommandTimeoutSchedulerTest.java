package com.eric.governanceApi.governanceApi.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.command.service.CommandTimeoutScheduler;
import com.eric.governanceApi.governanceApi.command.service.CommandTimeouts;
import com.eric.governanceApi.governanceApi.support.Build;

class CommandTimeoutSchedulerTest {

    private final CommandRecordRepository commands = mock(CommandRecordRepository.class);
    private final CommandTimeoutScheduler scheduler = new CommandTimeoutScheduler(commands, new CommandTimeouts(300, 2, 60));

    private CommandRecord sent(Device device, DeviceCommands type, long secondsAgo) {
        CommandRecord record = Build.pending(device, type, null);
        record.setSentAt(Instant.now().minusSeconds(secondsAgo));
        when(commands.findByStatus(CommandStatus.PENDING)).thenReturn(List.of(record));
        return record;
    }

    @Test
    void expiresACommandOlderThanTheDefaultTimeoutAndFreesTheDevice() {
        Device device = Build.device("dev-1", DeviceStatus.COMMAND_PENDING);
        CommandRecord record = sent(device, DeviceCommands.REBOOT, 301);

        scheduler.processCommandTimeouts();

        assertEquals(CommandStatus.TIMEOUT, record.getStatus());
        assertNotNull(record.getCompletedAt());
        assertEquals(DeviceStatus.ACTIVE, device.getStatus());
    }

    @Test
    void keepsACommandThatIsStillInsideTheTimeout() {
        Device device = Build.device("dev-1", DeviceStatus.COMMAND_PENDING);
        CommandRecord record = sent(device, DeviceCommands.REBOOT, 200);

        scheduler.processCommandTimeouts();

        assertEquals(CommandStatus.PENDING, record.getStatus());
        assertEquals(DeviceStatus.COMMAND_PENDING, device.getStatus());
    }

    @Test
    void anExpiredUpdateAlsoClearsTheVersionBeingAttempted() {
        Device device = Build.device("dev-1", DeviceStatus.COMMAND_PENDING);
        device.setAttemptedFirmwareVersion(Build.version(Build.firmware("app"), "2.0", FirmwareStatus.STAGED, 0));
        sent(device, DeviceCommands.UPDATE, 400);

        scheduler.processCommandTimeouts();

        assertNull(device.getAttemptedFirmwareVersion());
    }

    @Test
    void aDeviceThatSleepsGetsTwoCyclesPlusMarginBeforeTimingOut() {
        Device device = Build.device("dev-1", DeviceStatus.COMMAND_PENDING);
        FirmwareVersion sleepy = Build.version(Build.firmware("app"), "1.0", FirmwareStatus.DEPLOYED, 1);
        sleepy.setDeepSleepEnabled(true);
        sleepy.setDeepSleepIntervalS(600);
        device.setFirmwareVersion(sleepy);

        CommandRecord record = sent(device, DeviceCommands.REBOOT, 1000);
        scheduler.processCommandTimeouts();
        assertEquals(CommandStatus.PENDING, record.getStatus());

        record.setSentAt(Instant.now().minusSeconds(1261));
        scheduler.processCommandTimeouts();
        assertEquals(CommandStatus.TIMEOUT, record.getStatus());
    }

    @Test
    void doesNotChangeADeviceThatAlreadyLeftCommandPending() {
        Device device = Build.device("dev-1", DeviceStatus.REVOKED);
        sent(device, DeviceCommands.REBOOT, 400);

        scheduler.processCommandTimeouts();

        assertEquals(DeviceStatus.REVOKED, device.getStatus());
    }

    @Test
    void anUnansweredPlatformSetSaysTheDeviceMayHaveMoved() {
        Device device = Build.device("dev-1", DeviceStatus.COMMAND_PENDING);
        FirmwareVersion sleepy = Build.version(Build.firmware("app"), "1.0", FirmwareStatus.DEPLOYED, 1);
        sleepy.setDeepSleepEnabled(true);
        sleepy.setDeepSleepIntervalS(30);
        device.setFirmwareVersion(sleepy);

        CommandRecord record = sent(device, DeviceCommands.PLATFORM_SET, 200);   // two cycles are 120 s
        scheduler.processCommandTimeouts();
        assertEquals(CommandStatus.PENDING, record.getStatus());

        record.setSentAt(Instant.now().minusSeconds(301));
        scheduler.processCommandTimeouts();
        assertEquals(CommandStatus.TIMEOUT, record.getStatus());
        assertTrue(record.getErrorMessage().contains("plataforma nova"), record.getErrorMessage());
    }
}
