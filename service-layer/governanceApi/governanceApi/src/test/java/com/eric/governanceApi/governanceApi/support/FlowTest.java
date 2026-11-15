package com.eric.governanceApi.governanceApi.support;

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

import com.eric.governanceApi.governanceApi.audit.AuditService;
import com.eric.governanceApi.governanceApi.config.AgentClient;
import com.eric.governanceApi.governanceApi.enums.GroupRole;
import com.eric.governanceApi.governanceApi.enums.TargetChip;
import com.eric.governanceApi.governanceApi.enums.status.DeviceStatus;
import com.eric.governanceApi.governanceApi.enums.status.FirmwareStatus;
import com.eric.governanceApi.governanceApi.model.entity.Device;
import com.eric.governanceApi.governanceApi.model.entity.DeviceGroup;
import com.eric.governanceApi.governanceApi.model.entity.DeviceGroupMembership;
import com.eric.governanceApi.governanceApi.model.entity.Firmware;
import com.eric.governanceApi.governanceApi.model.entity.FirmwareVersion;
import com.eric.governanceApi.governanceApi.model.entity.UserGroupAssignment;
import com.eric.governanceApi.governanceApi.model.response.AgentBroadcastResultDTO;
import com.eric.governanceApi.governanceApi.service.CommandsService;
import com.eric.governanceApi.governanceApi.service.DeviceProvisioningService;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceCommandHandler;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceProvisionedHandler;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceRollbackHandler;
import com.eric.governanceApi.governanceApi.service.EventHandlers.DeviceUpdatedHandler;
import com.eric.governanceApi.governanceApi.service.FirmwareService;
import com.eric.governanceApi.governanceApi.service.FirmwareStorageService;
import com.eric.governanceApi.governanceApi.service.GroupService;
import com.eric.governanceApi.governanceApi.service.KeycloakDeviceClientService;
import com.eric.governanceApi.governanceApi.service.SensorService;

// Base of the flow tests: real services and repositories on a throwaway Postgres with the
// Flyway schema. What leaves the application (agent, storage, Keycloak) is simulated.
// Each test runs in a transaction that is rolled back.
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ FirmwareService.class, SensorService.class, CommandsService.class, DeviceProvisioningService.class,
          GroupService.class, DeviceUpdatedHandler.class, DeviceCommandHandler.class,
          DeviceRollbackHandler.class, DeviceProvisionedHandler.class })
public abstract class FlowTest {

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        TestPostgres.register(registry);
    }

    @MockitoBean protected AgentClient agent;
    @MockitoBean protected FirmwareStorageService storage;
    @MockitoBean protected KeycloakDeviceClientService keycloak;
    @MockitoBean protected AuditService audit;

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

    protected Firmware firmware(String name, TargetChip chip, String ownerGroupId) {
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

    protected Device device(String name, DeviceStatus status, TargetChip chip, FirmwareVersion running) {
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
