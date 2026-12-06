package com.eric.governanceApi.governanceApi.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.ProvisioningToken;
import com.eric.governanceApi.governanceApi.group.repository.DeviceGroupMembershipRepository;
import com.eric.governanceApi.governanceApi.group.repository.DeviceGroupRepository;
import com.eric.governanceApi.governanceApi.group.repository.UserGroupAssignmentRepository;
import com.eric.governanceApi.governanceApi.group.service.Groups;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.device.repository.ProvisioningTokenRepository;
import com.eric.governanceApi.governanceApi.device.service.DeviceRevokeService;
import com.eric.governanceApi.governanceApi.live.service.HotStateService;
import com.eric.governanceApi.governanceApi.device.client.KeycloakDeviceClientService;
import com.eric.governanceApi.governanceApi.device.service.PendingDeviceCleanupScheduler;
import com.eric.governanceApi.governanceApi.support.Build;

// Revoking a device and discarding the ones that never activated
class DeviceHousekeepingTest {

    private final DeviceRepository devices = mock(DeviceRepository.class);
    private final KeycloakDeviceClientService keycloak = mock(KeycloakDeviceClientService.class);
    private final HotStateService hotState = mock(HotStateService.class);
    private final DeviceRevokeService revokeService = new DeviceRevokeService(devices, keycloak, hotState, event -> { });

    private final ProvisioningTokenRepository tokens = mock(ProvisioningTokenRepository.class);
    private final DeviceGroupMembershipRepository memberships = mock(DeviceGroupMembershipRepository.class);
    private final PendingDeviceCleanupScheduler cleanup = new PendingDeviceCleanupScheduler(tokens, devices,
            new Groups(mock(DeviceGroupRepository.class), memberships, mock(UserGroupAssignmentRepository.class)));

    @Test
    void revokingRemovesTheCredentialsAndTheLiveState() throws Exception {
        Device device = Build.device("dev-1", DeviceStatus.ACTIVE);
        device.setKeycloakInternalId("kc-internal-1");
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(device));

        revokeService.revokeDevice("dev-1");

        assertEquals(DeviceStatus.REVOKED, device.getStatus());
        verify(keycloak).deleteClient("kc-internal-1");
        verify(hotState).evict("dev-1");
    }

    @Test
    void revokingTwiceIsAConflict() {
        when(devices.findByDeviceId("dev-1")).thenReturn(Optional.of(Build.device("dev-1", DeviceStatus.REVOKED)));

        assertThrows(ConflictException.class, () -> revokeService.revokeDevice("dev-1"));
        verify(keycloak, never()).deleteClient(any());
    }

    @Test
    void revokingAnUnknownDeviceIsNotFound() {
        when(devices.findByDeviceId("ghost")).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> revokeService.revokeDevice("ghost"));
    }

    @Test
    void anExpiredTokenRemovesTheDeviceThatNeverActivated() {
        Device pending = Build.device("dev-1", DeviceStatus.PENDING);
        when(tokens.findByExpBeforeAndUsedFalse(any())).thenReturn(List.of(new ProvisioningToken(pending, 60)));

        cleanup.cleanupExpiredPendingDevices();

        verify(memberships).deleteByDeviceId(pending.getId());
        verify(devices).delete(pending);
    }

    @Test
    void anExpiredTokenNeverRemovesADeviceThatLeftPending() {
        Device active = Build.device("dev-1", DeviceStatus.ACTIVE);
        when(tokens.findByExpBeforeAndUsedFalse(any())).thenReturn(List.of(new ProvisioningToken(active, 60)));

        cleanup.cleanupExpiredPendingDevices();

        verify(devices, never()).delete(any());
    }
}
