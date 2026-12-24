package com.eric.governanceApi.governanceApi.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;

import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.dto.CommandRequest;
import com.eric.governanceApi.governanceApi.command.dto.CommandResultResponseDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandBatchRepository;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.command.service.CommandsService;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// WIFI_SET / WIFI_SWITCH: who sends them, what is validated and that the password is never stored
class WifiCommandFlowTest extends FlowTest {

    private static final String PASSWORD = "abcdefgh";

    @Autowired CommandsService commands;
    @Autowired CommandRecordRepository records;
    @Autowired CommandBatchRepository batches;

    private Device esp(String name) {
        return device(name, DeviceStatus.ACTIVE, "ESP32_S3", null);
    }

    private CommandResultResponseDTO send(DeviceCommands command, Map<String, Object> params, Device... targets)
            throws Exception {
        sync();
        return commands.execute(new CommandRequest(command,
            List.of(targets).stream().map(Device::getDeviceId).toList(), params));
    }

    private Device memberDevice() {
        DeviceGroup team = group("team");
        Device target = esp("a");
        join(target, team);
        assign("member-1", team, GroupRole.MEMBER);
        TestAuth.user("member-1");
        return target;
    }

    @Test
    void memberSendsWifiSet() throws Exception {
        Device target = memberDevice();

        CommandResultResponseDTO result = send(DeviceCommands.WIFI_SET, Map.of("ssid", "novo", "password", PASSWORD), target);

        assertEquals(List.of(target.getDeviceId()), result.publishedTo());
        verify(agent).broadcastCommands(eq(DeviceCommands.WIFI_SET),
            eq(Map.of("ssid", "novo", "password", PASSWORD)), eq(List.of(target.getDeviceId())));
    }

    @Test
    void viewerCannotSendWifiSet() {
        DeviceGroup team = group("team");
        Device target = esp("a");
        join(target, team);
        assign("viewer-1", team, GroupRole.VIEWER);
        TestAuth.user("viewer-1");

        assertThrows(SecurityException.class,
            () -> send(DeviceCommands.WIFI_SET, Map.of("ssid", "novo", "password", PASSWORD), target));
    }

    @Test
    void memberSendsWifiSwitch() throws Exception {
        Device target = memberDevice();

        send(DeviceCommands.WIFI_SWITCH, null, target);

        verify(agent).broadcastCommands(eq(DeviceCommands.WIFI_SWITCH), eq(Map.of()), eq(List.of(target.getDeviceId())));
    }

    @Test
    void wifiSetNeverStoresThePassword() throws Exception {
        Device sent = esp("a");
        Device skipped = device("pi", DeviceStatus.ACTIVE, "LINUX_ARM64", null);

        send(DeviceCommands.WIFI_SET, Map.of("ssid", "novo", "password", PASSWORD), sent, skipped);
        sync();

        List<String> stored = new ArrayList<>();
        records.findAll().forEach(r -> stored.add(r.getPayload()));
        batches.findAll().forEach(b -> stored.add(b.getPayload()));
        assertEquals(3, stored.size());
        for (String payload : stored) {
            assertFalse(payload.contains(PASSWORD), payload);
            assertTrue(payload.contains("\"ssid\":\"novo\"") && payload.contains("\"password\":\"***\""), payload);
        }

        ArgumentCaptor<String> details = ArgumentCaptor.forClass(String.class);
        verify(audit).record(any(), any(), any(), eq("COMMAND"), eq("WIFI_SET"), details.capture(), eq(true), any());
        assertFalse(String.valueOf(details.getValue()).contains(PASSWORD));
    }

    @Test
    void wifiSetRejectsBadInput() {
        Device target = esp("a");
        String ssid33 = "x".repeat(33);
        String pass64 = "p".repeat(64);

        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.WIFI_SET, Map.of("ssid", "", "password", PASSWORD), target));
        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.WIFI_SET, Map.of("ssid", ssid33, "password", PASSWORD), target));
        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.WIFI_SET, Map.of("ssid", "novo", "password", "1234567"), target));
        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.WIFI_SET, Map.of("ssid", "novo", "password", pass64), target));
        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.WIFI_SET, Map.of("ssid", "novo"), target));
        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.WIFI_SET, Map.of("ssid", "a\nb", "password", PASSWORD), target));
    }

    @Test
    void wifiSetAcceptsAnOpenNetwork() throws Exception {
        Device target = esp("a");

        send(DeviceCommands.WIFI_SET, Map.of("ssid", "aberta", "password", ""), target);

        verify(agent).broadcastCommands(eq(DeviceCommands.WIFI_SET), eq(Map.of("ssid", "aberta", "password", "")), any());
    }

    @Test
    void wifiSetKeepsUnicodeSsid() throws Exception {
        Device target = esp("a");
        String ssid = "Casa \"2\" ção";     // 15 bytes

        send(DeviceCommands.WIFI_SET, Map.of("ssid", ssid, "password", PASSWORD), target);
        sync();

        verify(agent).broadcastCommands(eq(DeviceCommands.WIFI_SET), eq(Map.of("ssid", ssid, "password", PASSWORD)), any());
        CommandRecord record = records.findAll().get(0);
        assertTrue(record.getPayload().contains("Casa \\\"2\\\" ção"), record.getPayload());
    }

    @Test
    void wifiSsidLimitIsInBytes() {
        Device target = esp("a");
        String ssid = "ç".repeat(17);       // 17 chars, 34 bytes

        assertThrows(IllegalArgumentException.class,
            () -> send(DeviceCommands.WIFI_SET, Map.of("ssid", ssid, "password", PASSWORD), target));
    }

    @Test
    void wifiSwitchIsSkippedOnLinux() throws Exception {
        Device linux = device("pi", DeviceStatus.ACTIVE, "LINUX_ARM64", null);

        CommandResultResponseDTO result = send(DeviceCommands.WIFI_SWITCH, null, linux);
        sync();

        assertEquals(List.of(linux.getDeviceId()), result.skipped());
        assertEquals(CommandStatus.SKIPPED, records.findAll().get(0).getStatus());
    }

    @Test
    void deviceErrorCodesMatchTheFirmware() {
        assertEquals(31, DeviceError.WIFI_SWITCH_FAILED.ordinal());
        assertEquals(32, DeviceError.WIFI_ON_BACKUP.ordinal());
        assertEquals(33, DeviceError.PLATFORM_SET_FAILED.ordinal());
        assertEquals(34, DeviceError.IDENTITY_RESTORED.ordinal());
        assertEquals(35, DeviceError.UNKNOWN.ordinal());
    }
}
