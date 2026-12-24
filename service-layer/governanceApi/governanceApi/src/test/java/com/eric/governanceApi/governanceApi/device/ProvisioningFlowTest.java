package com.eric.governanceApi.governanceApi.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.eric.governanceApi.governanceApi.group.domain.GroupRole;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.group.domain.DeviceGroup;
import com.eric.governanceApi.governanceApi.firmware.domain.Firmware;
import com.eric.governanceApi.governanceApi.device.domain.ProvisioningToken;
import com.eric.governanceApi.governanceApi.device.dto.DeviceRegistrationRequest;
import com.eric.governanceApi.governanceApi.device.dto.RegisterDeviceRequest;
import com.eric.governanceApi.governanceApi.device.dto.CreatedKeycloakClient;
import com.eric.governanceApi.governanceApi.device.dto.DeviceCredentialsDTO;
import com.eric.governanceApi.governanceApi.device.dto.PendingDeviceDTO;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.device.service.DeviceProvisioningService;
import com.eric.governanceApi.governanceApi.event.handler.DeviceProvisionedHandler;
import com.eric.governanceApi.governanceApi.support.Events;
import com.eric.governanceApi.governanceApi.support.FlowTest;
import com.eric.governanceApi.governanceApi.support.TestAuth;

// From "register" to "active": token rules, activation by the device and discarding
@ExtendWith(OutputCaptureExtension.class)
class ProvisioningFlowTest extends FlowTest {

    @Autowired DeviceProvisioningService provisioning;
    @Autowired DeviceProvisionedHandler provisioned;
    @Autowired DeviceRepository devices;

    @BeforeEach
    void aProvisioningFirmwareAndAKeycloakThatAnswers() {
        Firmware prov = firmware("prov-esp32", "ESP32_S3", null);
        prov.setProvisioningFirmware(true);
        version(prov, "1.0", FirmwareStatus.STAGED);
        when(keycloak.createClient(any())).thenAnswer(call ->
            new CreatedKeycloakClient("kc-internal", call.getArgument(0), "secret-123"));
    }

    private static DeviceRegistrationRequest activation(String deviceId, String token, String mac) {
        DeviceRegistrationRequest request = new DeviceRegistrationRequest();
        request.setDeviceId(deviceId);
        request.setProvisioningToken(token);
        request.setMacAddress(mac);
        return request;
    }

    private ProvisioningToken register(String name) {
        ProvisioningToken token = provisioning.registerDevice(new RegisterDeviceRequest(name, null, "ESP32_S3"));
        sync();
        return token;
    }

    private Device reloaded(ProvisioningToken token) {
        return devices.findByDeviceId(token.getDevice().getDeviceId()).orElseThrow();
    }

    @Test
    void registeringCreatesAPendingDeviceWithAOneDayToken() {
        ProvisioningToken token = register("sensor-1");

        Device device = reloaded(token);
        assertEquals(DeviceStatus.PENDING, device.getStatus());
        assertEquals("admin-1", device.getIssuedByActorId());
        assertEquals(32, token.getToken().length());
        assertEquals(86400, token.getExp().getEpochSecond() - token.getIat().getEpochSecond());
    }

    // Whoever reads the log must not be able to activate a device in its place
    @Test
    void theTokenAndTheSecretNeverGoToTheLog(CapturedOutput log) {
        ProvisioningToken token = register("sensor-1");

        provisioning.processDeviceRegistration(
            activation(token.getDevice().getDeviceId(), token.getToken(), "AA:BB:CC:00:00:01"));

        assertTrue(log.getAll().contains(token.getDevice().getDeviceId()));
        assertFalse(log.getAll().contains(token.getToken()));
        assertFalse(log.getAll().contains("secret-123"));
    }

    @Test
    void activationHandsOutCredentialsAndMovesTheDeviceToProvisioning() {
        ProvisioningToken token = register("sensor-1");
        DeviceRegistrationRequest request = activation(token.getDevice().getDeviceId(), token.getToken(), "AA:BB:CC:00:00:01");
        request.setHardwareModel("Raspberry Pi 4 Model B Rev 1.4");

        DeviceCredentialsDTO credentials = provisioning.processDeviceRegistration(request);
        sync();

        Device device = reloaded(token);
        assertEquals(token.getDevice().getDeviceId(), credentials.clientId());
        assertEquals("secret-123", credentials.clientSecret());
        assertEquals(DeviceStatus.PROVISIONING, device.getStatus());
        assertEquals("AA:BB:CC:00:00:01", device.getMacAddress());
        assertEquals("Raspberry Pi 4 Model B Rev 1.4", device.getHardwareModel());
        assertEquals("kc-internal", device.getKeycloakInternalId());
        assertEquals("1.0", device.getFirmwareVersion().getVersion());
    }

    @Test
    void theFirstStatusOfTheDeviceMakesItActive() {
        ProvisioningToken token = register("sensor-1");
        String deviceId = token.getDevice().getDeviceId();
        provisioning.processDeviceRegistration(activation(deviceId, token.getToken(), "AA:BB:CC:00:00:01"));
        sync();

        provisioned.process(Events.of("DEVICE_PROVISIONED", deviceId));
        sync();

        assertEquals(DeviceStatus.ACTIVE, reloaded(token).getStatus());
        assertEquals(FirmwareStatus.DEPLOYED, reloaded(token).getFirmwareVersion().getStatus());
    }

    @Test
    void aTokenWorksOnlyOnce() {
        ProvisioningToken token = register("sensor-1");
        String deviceId = token.getDevice().getDeviceId();
        provisioning.processDeviceRegistration(activation(deviceId, token.getToken(), "AA:BB:CC:00:00:01"));
        sync();

        assertThrows(SecurityException.class,
            () -> provisioning.processDeviceRegistration(activation(deviceId, token.getToken(), "AA:BB:CC:00:00:01")));
    }

    @Test
    void aMacAlreadyInUseIsRefusedWithoutNamingTheOtherDevice() {
        ProvisioningToken first = register("sensor-1");
        String firstId = first.getDevice().getDeviceId();
        provisioning.processDeviceRegistration(activation(firstId, first.getToken(), "AA:BB:CC:00:00:09"));
        sync();

        ProvisioningToken second = register("sensor-2");
        var e = assertThrows(com.eric.governanceApi.governanceApi.shared.exception.ConflictException.class,
            () -> provisioning.processDeviceRegistration(activation(second.getDevice().getDeviceId(), second.getToken(), "AA:BB:CC:00:00:09")));
        // the activation route is public: the answer must not reveal another device's id or status
        org.junit.jupiter.api.Assertions.assertFalse(e.getMessage().contains(firstId), e.getMessage());
        org.junit.jupiter.api.Assertions.assertFalse(e.getMessage().contains("PROVISIONING"), e.getMessage());
    }

    @Test
    void anUnknownOrExpiredTokenIsRefused() {
        assertThrows(ResourceNotFoundException.class, () -> provisioning.processDeviceRegistration(
            activation("00000000-0000-0000-0000-000000000000", "0123456789abcdef0123456789abcdef", "AA:BB:CC:00:00:01")));

        ProvisioningToken expired = provisioning.registerDevice(new RegisterDeviceRequest("old", null, null), -10);
        sync();
        assertThrows(SecurityException.class, () -> provisioning.processDeviceRegistration(
            activation(expired.getDevice().getDeviceId(), expired.getToken(), "AA:BB:CC:00:00:02")));
        verify(keycloak, never()).createClient(any());
    }

    @Test
    void aTokenOnlyActivatesTheDeviceItWasIssuedFor() {
        ProvisioningToken token = register("sensor-1");

        assertThrows(SecurityException.class, () -> provisioning.processDeviceRegistration(
            activation("11111111-1111-1111-1111-111111111111", token.getToken(), "AA:BB:CC:00:00:01")));
    }

    @Test
    void theSameHardwareCannotBecomeASecondDevice() {
        ProvisioningToken first = register("sensor-1");
        provisioning.processDeviceRegistration(
            activation(first.getDevice().getDeviceId(), first.getToken(), "AA:BB:CC:00:00:01"));
        ProvisioningToken second = register("sensor-2");

        assertThrows(ConflictException.class, () -> provisioning.processDeviceRegistration(
            activation(second.getDevice().getDeviceId(), second.getToken(), "AA:BB:CC:00:00:01")));
    }

    @Test
    void activationNeedsAProvisioningFirmwareForThatHardware() {
        ProvisioningToken token = provisioning.registerDevice(new RegisterDeviceRequest("pi", null, "LINUX_ARM64"));
        sync();

        assertThrows(ResourceNotFoundException.class, () -> provisioning.processDeviceRegistration(
            activation(token.getDevice().getDeviceId(), token.getToken(), "AA:BB:CC:00:00:09")));
    }

    @Test
    void aUserProvisionsOnlyIntoAGroupTheyManage() {
        DeviceGroup team = group("team");
        assign("member-1", team, GroupRole.MEMBER);
        assign("viewer-1", team, GroupRole.VIEWER);
        sync();

        TestAuth.user("viewer-1");
        assertThrows(SecurityException.class,
            () -> provisioning.registerDevice(new RegisterDeviceRequest("a", team.getGroupId(), null)));

        TestAuth.user("member-1");
        assertThrows(SecurityException.class,
            () -> provisioning.registerDevice(new RegisterDeviceRequest("a", null, null)));
        assertNotNull(provisioning.registerDevice(new RegisterDeviceRequest("a", team.getGroupId(), null)));
    }

    @Test
    void thePendingListShowsAUserOnlyTheDevicesOfTheirGroups() {
        DeviceGroup team = group("team");
        assign("member-1", team, GroupRole.MEMBER);
        provisioning.registerDevice(new RegisterDeviceRequest("in-team", team.getGroupId(), null));
        provisioning.registerDevice(new RegisterDeviceRequest("no-group", null, null));
        sync();

        assertEquals(2, provisioning.listPending().size());

        TestAuth.user("member-1");
        List<String> mine = provisioning.listPending().stream().map(PendingDeviceDTO::name).toList();
        assertEquals(List.of("in-team"), mine);
    }

    @Test
    void discardingRemovesADeviceThatNeverActivatedButNotAnActivatedOne() {
        ProvisioningToken never = register("never");
        ProvisioningToken activated = register("activated");
        provisioning.processDeviceRegistration(
            activation(activated.getDevice().getDeviceId(), activated.getToken(), "AA:BB:CC:00:00:01"));
        sync();

        provisioning.discardPending(never.getDevice().getDeviceId());
        sync();
        assertTrue(devices.findByDeviceId(never.getDevice().getDeviceId()).isEmpty());

        assertThrows(ConflictException.class, () -> provisioning.discardPending(activated.getDevice().getDeviceId()));
    }

    @Test
    void thePackageNetworksAreKeptOnTheDevice() {
        Device device = device("new", DeviceStatus.PENDING, "ESP32_S3", null);

        provisioning.rememberNetworks(device.getDeviceId(), "lab", "spare");
        sync();

        Device stored = devices.findByDeviceId(device.getDeviceId()).orElseThrow();
        assertEquals("lab", stored.getWifiSsid());
        assertEquals("spare", stored.getBackupSsid());
    }
}
