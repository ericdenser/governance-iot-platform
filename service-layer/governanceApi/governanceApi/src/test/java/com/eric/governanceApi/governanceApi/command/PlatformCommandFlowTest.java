package com.eric.governanceApi.governanceApi.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.dto.CommandRequest;
import com.eric.governanceApi.governanceApi.command.dto.CommandResultResponseDTO;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import com.eric.governanceApi.governanceApi.command.service.CommandsService;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// PLATFORM_SET: a mistake takes the device away from this platform, so only an admin sends it
class PlatformCommandFlowTest extends FlowTest {

    private static final Map<String, Object> ADDRESS = Map.of(
        "mqtt_uri", "mqtts://new.example:8883", "keycloak_url", "https://new.example/auth", "realm", "IOT-REALM");

    @Autowired CommandsService commands;
    @Autowired CommandRecordRepository records;

    private CommandResultResponseDTO send(Map<String, Object> params, Device... targets) throws Exception {
        sync();
        return commands.execute(new CommandRequest(DeviceCommands.PLATFORM_SET,
            List.of(targets).stream().map(Device::getDeviceId).toList(), params));
    }

    @Test
    void anAdminSendsItAndLinuxIsSkipped() throws Exception {
        Device esp = device("a", DeviceStatus.ACTIVE, "ESP32_S3", null);
        Device linux = device("pi", DeviceStatus.ACTIVE, "LINUX_ARM64", null);

        CommandResultResponseDTO result = send(ADDRESS, esp, linux);
        sync();

        assertEquals(List.of(esp.getDeviceId()), result.publishedTo());
        assertEquals(List.of(linux.getDeviceId()), result.skipped());
        verify(agent).broadcastCommands(eq(DeviceCommands.PLATFORM_SET), eq(ADDRESS), eq(List.of(esp.getDeviceId())));
        records.findAll().forEach(r -> assertEquals(
            "{\"mqtt_uri\":\"mqtts://new.example:8883\",\"keycloak_url\":\"https://new.example/auth\",\"realm\":\"IOT-REALM\"}",
            r.getPayload()));
        assertTrue(records.findAll().stream().anyMatch(r -> r.getStatus() == CommandStatus.SKIPPED));
    }

    @Test
    void notEvenTheOwnerOfTheGroupSendsIt() {
        DeviceGroup team = group("team");
        Device mine = device("a", DeviceStatus.ACTIVE, "ESP32_S3", null);
        join(mine, team);
        assign("owner-1", team, GroupRole.OWNER);
        TestAuth.user("owner-1");

        assertThrows(SecurityException.class, () -> send(ADDRESS, mine));
        verify(agent, never()).broadcastCommands(any(), any(), any());
    }

    @Test
    void theTrailingSlashIsDropped() throws Exception {
        Device esp = device("a", DeviceStatus.ACTIVE, "ESP32_S3", null);
        Map<String, Object> typed = new HashMap<>(ADDRESS);
        typed.put("keycloak_url", " https://new.example/auth/ ");

        send(typed, esp);

        verify(agent).broadcastCommands(eq(DeviceCommands.PLATFORM_SET), eq(ADDRESS), any());
    }

    @ParameterizedTest
    @CsvSource({ "mqtt_uri,http://new.example", "mqtt_uri,mqtt://", "mqtt_uri,mqtt://:1883", "mqtt_uri,mqtt://a b:1883",
                 "mqtt_uri,'mqtt://a\"b'", "mqtt_uri,", "keycloak_url,ftp://new.example", "keycloak_url,new.example",
                 "realm,", "realm,a/b", "realm,a b" })
    void refusesWhatTheFirmwareWouldRefuse(String field, String value) {
        Device esp = device("a", DeviceStatus.ACTIVE, "ESP32_S3", null);
        Map<String, Object> bad = new HashMap<>(ADDRESS);
        bad.put(field, value);

        assertThrows(IllegalArgumentException.class, () -> send(bad, esp));
        verify(agent, never()).broadcastCommands(any(), any(), any());
    }
}
