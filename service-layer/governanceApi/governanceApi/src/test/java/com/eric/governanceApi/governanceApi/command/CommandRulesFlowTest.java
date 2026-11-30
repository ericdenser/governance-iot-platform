package com.eric.governanceApi.governanceApi.command;

import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.command.dto.CommandRequest;
import com.eric.governanceApi.governanceApi.command.dto.AgentBroadcastResultDTO;
import com.eric.governanceApi.governanceApi.command.dto.CommandResultResponseDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.command.service.CommandsService;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// Who may command which device, and the limits of each command
class CommandRulesFlowTest extends FlowTest {

    @Autowired CommandsService commands;
    @Autowired DeviceRepository devices;
    @Autowired CommandRecordRepository records;

    private Device activeDevice(String name) {
        return device(name, DeviceStatus.ACTIVE, "ESP32_S3", null);
    }

    private CommandResultResponseDTO send(DeviceCommands command, Map<String, Object> params, Device... targets)
            throws Exception {
        sync();
        return commands.execute(new CommandRequest(command,
            List.of(targets).stream().map(Device::getDeviceId).toList(), params));
    }

    @Test
    void rebootUsesThreeSecondsWhenNoDelayIsGiven() throws Exception {
        send(DeviceCommands.REBOOT, null, activeDevice("a"));

        verify(agent).broadcastCommands(eq(DeviceCommands.REBOOT), eq(Map.of("delay_ms", 3000)), any());
    }

    @Test
    void deepSleepRequiresADurationBetweenTenSecondsAndThreeDays() throws Exception {
        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.DEEP_SLEEP, null, activeDevice("a")));
        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.DEEP_SLEEP, Map.of("duration_s", 9), activeDevice("b")));
        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.DEEP_SLEEP, Map.of("duration_s", 259201), activeDevice("c")));
    }

    @Test
    void deepSleepInsideTheLimitsIsPublished() throws Exception {
        send(DeviceCommands.DEEP_SLEEP, Map.of("duration_s", 3600), activeDevice("a"));

        verify(agent).broadcastCommands(eq(DeviceCommands.DEEP_SLEEP), eq(Map.of("duration_s", 3600)), any());
    }

    @Test
    void aBusyOrInactiveDeviceIsSkipped() throws Exception {
        Device busy = device("busy", DeviceStatus.COMMAND_PENDING, "ESP32_S3", null);
        Device pending = device("pending", DeviceStatus.PENDING, "ESP32_S3", null);

        CommandResultResponseDTO result = send(DeviceCommands.REBOOT, null, busy, pending);

        assertEquals(2, result.skipped().size());
        verify(agent, never()).broadcastCommands(any(), any(), any());
    }

    @Test
    void aCommandTheHardwareDoesNotAcceptSkipsThatDeviceOnly() throws Exception {
        Device linux = device("pi", DeviceStatus.ACTIVE, "LINUX_ARM64", null);
        Device esp = activeDevice("esp");

        CommandResultResponseDTO result = send(DeviceCommands.DEEP_SLEEP, Map.of("duration_s", 3600), linux, esp);
        sync();

        assertEquals(List.of(linux.getDeviceId()), result.skipped());
        CommandRecord skipped = records.findAll().stream()
            .filter(r -> r.getTargetDevice().getDeviceId().equals(linux.getDeviceId())).findFirst().orElseThrow();
        assertEquals(CommandStatus.SKIPPED, skipped.getStatus());
        assertEquals("Linux ARM64 não aceita o comando DEEP_SLEEP.", skipped.getErrorMessage());
        assertEquals(DeviceStatus.ACTIVE, devices.findByDeviceId(linux.getDeviceId()).orElseThrow().getStatus());
        verify(agent).broadcastCommands(eq(DeviceCommands.DEEP_SLEEP), any(), eq(List.of(esp.getDeviceId())));
    }

    @Test
    void aMemberCommandsOnlyDevicesOfTheirGroups() throws Exception {
        DeviceGroup team = group("team");
        Device mine = activeDevice("mine");
        Device notMine = activeDevice("not-mine");
        join(mine, team);
        assign("member-1", team, GroupRole.MEMBER);
        TestAuth.user("member-1");

        CommandResultResponseDTO result = send(DeviceCommands.REBOOT, null, mine, notMine);
        sync();

        assertEquals(List.of(mine.getDeviceId()), result.publishedTo());
        assertEquals(DeviceStatus.ACTIVE, devices.findByDeviceId(notMine.getDeviceId()).orElseThrow().getStatus());
    }

    @Test
    void aViewerCannotSendCommands() {
        DeviceGroup team = group("team");
        Device target = activeDevice("a");
        join(target, team);
        assign("viewer-1", team, GroupRole.VIEWER);
        TestAuth.user("viewer-1");

        assertThrows(SecurityException.class, () -> send(DeviceCommands.REBOOT, null, target));
    }

    @Test
    void whenTheBrokerPublishFailsTheCommandIsRecordedAndTheDeviceFreed() throws Exception {
        Device target = activeDevice("a");
        when(agent.broadcastCommands(any(), any(), any())).thenAnswer(call ->
            new AgentBroadcastResultDTO(List.of(), call.getArgument(2)));

        send(DeviceCommands.REBOOT, null, target);
        sync();

        assertEquals(DeviceStatus.ACTIVE, devices.findByDeviceId(target.getDeviceId()).orElseThrow().getStatus());
        assertEquals(CommandStatus.PUBLISH_FAILED, records.findAll().get(0).getStatus());
    }

    @Test
    void everyManualCommandIsAudited() throws Exception {
        Device target = activeDevice("a");

        send(DeviceCommands.REBOOT, null, target);

        verify(audit).record(eq("admin-1"), any(), any(), eq("COMMAND"), eq("REBOOT"), any(), eq(true), any());
    }
}
