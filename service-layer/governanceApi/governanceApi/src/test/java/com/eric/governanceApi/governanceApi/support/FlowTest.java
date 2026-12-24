package com.eric.governanceApi.governanceApi.support;

import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfileService;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.dataclient.service.DataClients;
import com.eric.governanceApi.governanceApi.access.service.AccessSnapshots;
import com.eric.governanceApi.governanceApi.dataclient.service.DataClientService;
import com.eric.governanceApi.governanceApi.dataclient.client.DataClientKeycloak;
import com.eric.governanceApi.governanceApi.command.service.CommandTimeouts;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareVersions;
import com.eric.governanceApi.governanceApi.error.service.DeviceErrors;
import com.eric.governanceApi.governanceApi.command.service.UpdateDeployment;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.eric.governanceApi.governanceApi.audit.service.AuditService;
import com.eric.governanceApi.governanceApi.command.client.AgentClient;
import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroupMembership;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.group.domain.UserGroupAssignment;
import com.eric.governanceApi.governanceApi.command.dto.AgentBroadcastResultDTO;
import com.eric.governanceApi.governanceApi.command.service.CommandsService;
import com.eric.governanceApi.governanceApi.device.service.DeviceProvisioningService;
import com.eric.governanceApi.governanceApi.event.handler.DeviceCommandHandler;
import com.eric.governanceApi.governanceApi.event.handler.DeviceProvisionedHandler;
import com.eric.governanceApi.governanceApi.event.handler.DeviceRollbackHandler;
import com.eric.governanceApi.governanceApi.event.handler.DeviceUpdatedHandler;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareService;
import com.eric.governanceApi.governanceApi.firmware.storage.FirmwareStorageService;
import com.eric.governanceApi.governanceApi.group.service.GroupService;
import com.eric.governanceApi.governanceApi.group.service.Groups;
import com.eric.governanceApi.governanceApi.sensor.service.Sensors;
import com.eric.governanceApi.governanceApi.device.client.KeycloakDeviceClientService;
import com.eric.governanceApi.governanceApi.sensor.service.SensorService;

// Base of the flow tests: real services and repositories on a throwaway Postgres with the
// Flyway schema. What leaves the application (agent, storage, Keycloak) is simulated.
// Each test runs in a transaction that is rolled back.
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ FirmwareService.class, SensorService.class, CommandsService.class, UpdateDeployment.class,
          Devices.class, PendingCommands.class, CommandTimeouts.class, FirmwareVersions.class, DeviceErrors.class, Groups.class, Sensors.class, DeviceProvisioningService.class,
          GroupService.class, DeviceUpdatedHandler.class, DeviceCommandHandler.class,
          DeviceRollbackHandler.class, DeviceProvisionedHandler.class, HardwareProfiles.class,
          HardwareProfileService.class, DataClients.class, DataClientService.class, AccessSnapshots.class })
public abstract class FlowTest {

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        TestPostgres.register(registry);
    }

    @MockitoBean protected AgentClient agent;
    @MockitoBean protected FirmwareStorageService storage;
    @MockitoBean protected KeycloakDeviceClientService keycloak;
    @MockitoBean protected AuditService audit;
    @MockitoBean protected DataClientKeycloak dataClientKeycloak;

    @Autowired protected TestEntityManager em;

    @BeforeEach
    void simulateTheOutsideWorld() {
        TestAuth.admin("admin-1");
        when(storage.presignDownloadUrl(any(), any())).thenReturn("http://storage/firmware.bin");
        // the agent publishes to every device unless a test says otherwise
        when(agent.broadcastCommands(any(), any(), any())).thenAnswer(call ->
            new AgentBroadcastResultDTO(call.getArgument(2), List.of()));
    }

    @AfterEach
    void logout() {
        TestAuth.clear();
    }

    // writes pending changes and forgets loaded objects, so the next read comes from the database
    protected void sync() {
        em.flush();
        em.clear();
    }

    protected Firmware firmware(String name, String chip, String ownerGroupId) {
        Firmware fw = new Firmware();
        fw.setFirmwareName(name);
        fw.setTargetChip(chip);
        fw.setOwnerGroupId(ownerGroupId);
        return em.persist(fw);
    }

    protected FirmwareVersion version(Firmware fw, String version, FirmwareStatus status) {
        FirmwareVersion v = new FirmwareVersion();
        v.setFirmware(fw);
        v.setVersion(version);
        v.setFilename("firmware_v" + version + "_" + fw.getFirmwareName() + ".bin");
        v.setOriginalFilename("build.bin");
        v.setSha256("sha-" + fw.getFirmwareName() + "-" + version);
        v.setSizeBytes(40_000);
        v.setStatus(status);
        fw.getVersions().add(v);
        return em.persist(v);
    }

    protected Device device(String name, DeviceStatus status, String chip, FirmwareVersion running) {
        Device d = new Device();
        d.setName(name);
        d.setStatus(status);
        d.setChip(chip);
        d.setFirmwareVersion(running);
        return em.persist(d);
    }

    protected DeviceGroup group(String name) {
        DeviceGroup g = new DeviceGroup();
        g.setName(name);
        return em.persist(g);
    }

    protected void assign(String userId, DeviceGroup group, GroupRole role) {
        em.persist(new UserGroupAssignment(userId, group, role, "admin-1", "admin"));
    }

    protected void join(Device device, DeviceGroup group) {
        em.persist(new DeviceGroupMembership(device, group, "admin-1", "admin"));
    }
}
