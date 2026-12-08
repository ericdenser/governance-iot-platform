package com.eric.governanceApi.governanceApi.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.device.web.MqttAuthController;

// What the broker asks before letting a client connect, publish or subscribe
class MqttAuthControllerTest {

    private static final String DEVICE = "11111111-1111-1111-1111-111111111111";
    private static final String OTHER = "22222222-2222-2222-2222-222222222222";
    private static final int READ = 1, WRITE = 2, SUBSCRIBE = 4;

    private final JwtDecoder decoder = mock(JwtDecoder.class);
    private final Devices devices = mock(Devices.class);
    private final MqttAuthController controller = new MqttAuthController(decoder, devices);

    private void registered(String deviceId, DeviceStatus status) {
        Device d = new Device();
        d.setDeviceId(deviceId);
        d.setStatus(status);
        when(devices.find(deviceId)).thenReturn(Optional.of(d));
    }

    @org.junit.jupiter.api.BeforeEach
    void knownDevice() {
        registered(DEVICE, DeviceStatus.ACTIVE);
    }

    @Test
    void onlyDevicesAndThePlatformAgentMayConnect() {
        assertTrue(controller.verify(tokenOf("agent-mqtt"), null).getBody().ok());
        // valid realm tokens that are not devices: a data client, a user through admin-cli, an unknown client
        assertFalse(controller.verify(tokenOf("data-farm-a1b2c3"), null).getBody().ok());
        assertFalse(controller.verify(tokenOf("admin-cli"), null).getBody().ok());
        assertFalse(controller.verify(tokenOf("iot-bff"), null).getBody().ok());
        assertFalse(controller.verify(tokenOf(OTHER), null).getBody().ok());
    }

    @Test
    void aRevokedDeviceCannotConnectEvenWithAValidToken() {
        registered(OTHER, DeviceStatus.REVOKED);
        assertFalse(controller.verify(tokenOf(OTHER), null).getBody().ok());
        registered(OTHER, DeviceStatus.PROVISIONING);
        assertTrue(controller.verify(tokenOf(OTHER), null).getBody().ok());
    }

    private String tokenOf(String clientId) {
        Jwt.Builder jwt = Jwt.withTokenValue("token-" + clientId).header("alg", "none").subject("sub");
        if (clientId != null) jwt.claim("azp", clientId);
        when(decoder.decode("token-" + clientId)).thenReturn(jwt.build());
        return "Bearer token-" + clientId;
    }

    private boolean mayUse(String clientId, String topic, int access) {
        return controller.acl(tokenOf(clientId), Map.of("topic", topic, "acc", access)).getBody().ok();
    }

    @Test
    void aValidTokenWithClientIdConnects() {
        assertTrue(controller.verify(tokenOf(DEVICE), null).getBody().ok());
    }

    @Test
    void connectingIsRefusedWithoutTokenWithABadTokenOrWithoutClientId() {
        when(decoder.decode("forged")).thenThrow(new BadJwtException("bad signature"));

        assertFalse(controller.verify(null, null).getBody().ok());
        assertFalse(controller.verify("Basic abc", null).getBody().ok());
        assertFalse(controller.verify("Bearer forged", null).getBody().ok());
        assertFalse(controller.verify(tokenOf(null), null).getBody().ok());
    }

    @Test
    void aDevicePublishesOnlyOnItsOwnTopics() {
        assertTrue(mayUse(DEVICE, "status/" + DEVICE, WRITE));
        assertTrue(mayUse(DEVICE, "telemetry/" + DEVICE, WRITE));
        assertTrue(mayUse(DEVICE, "error/" + DEVICE, WRITE));
        assertFalse(mayUse(DEVICE, "status/" + OTHER, WRITE));
        assertFalse(mayUse(DEVICE, "telemetry/" + OTHER, WRITE));
    }

    @Test
    void aDeviceReadsItsCommandsButCannotPublishCommands() {
        assertTrue(mayUse(DEVICE, "commands/" + DEVICE + "/#", SUBSCRIBE));
        assertTrue(mayUse(DEVICE, "commands/" + DEVICE, READ));
        assertFalse(mayUse(DEVICE, "commands/" + DEVICE, WRITE));
        assertFalse(mayUse(DEVICE, "commands/" + OTHER, READ));
    }

    @Test
    void aDeviceCannotListenToEverything() {
        assertFalse(mayUse(DEVICE, "#", SUBSCRIBE));
        assertFalse(mayUse(DEVICE, "status/#", SUBSCRIBE));
        assertFalse(mayUse(DEVICE, "commands/#", SUBSCRIBE));
        assertFalse(mayUse(DEVICE, "commands/" + DEVICE + "x/y", SUBSCRIBE));
    }

    @Test
    void theAgentUsesAnyTopic() {
        assertTrue(mayUse("agent-mqtt", "commands/" + DEVICE, WRITE));
        assertTrue(mayUse("agent-mqtt", "status/#", SUBSCRIBE));
    }

    @Test
    void aRequestWithoutTopicIsRefusedWithAReason() {
        var answer = controller.acl(tokenOf(DEVICE), null).getBody();

        assertFalse(answer.ok());
        assertEquals("topic null nao autorizado para " + DEVICE, answer.error());
    }
}
