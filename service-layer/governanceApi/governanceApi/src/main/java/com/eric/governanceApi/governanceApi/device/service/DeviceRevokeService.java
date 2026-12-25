package com.eric.governanceApi.governanceApi.device.service;

import com.eric.governanceApi.governanceApi.shared.web.LogContext;
import org.springframework.context.ApplicationEventPublisher;
import com.eric.governanceApi.governanceApi.shared.event.AccessChanged;

import com.eric.governanceApi.governanceApi.device.client.KeycloakDeviceClientService;
import com.eric.governanceApi.governanceApi.live.service.HotStateService;

import org.springframework.stereotype.Service;
import com.eric.governanceApi.governanceApi.audit.Auditable;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ConflictException;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.device.domain.Device;

import org.springframework.transaction.annotation.Transactional;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class DeviceRevokeService {
    private final DeviceRepository deviceRepository;
    private final KeycloakDeviceClientService keycloakDeviceClientService;
    private final HotStateService hotStateService;
    private final ApplicationEventPublisher events;

    public DeviceRevokeService(DeviceRepository deviceRepository,
                               KeycloakDeviceClientService keycloakDeviceClientService,
                               HotStateService hotStateService,
                               ApplicationEventPublisher events) {
        this.deviceRepository = deviceRepository;
        this.keycloakDeviceClientService = keycloakDeviceClientService;
        this.hotStateService = hotStateService;
        this.events = events;
    }



    @Auditable(action = AuditAction.DEVICE_REVOKED, targetType = "DEVICE", targetIdArg = 0)
    @Transactional
    public String revokeDevice(String deviceId) throws Exception {

        Device device = deviceRepository.findByDeviceId(deviceId)
            .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.DEVICE_NOT_FOUND,
                "Device " + deviceId + " não encontrado."));

        
        if (device.getStatus() == DeviceStatus.REVOKED) {
            throw new ConflictException(ErrorCode.INVALID_STATE_TRANSITION,
                "Device " + deviceId + " já revogado.");
        }

        try (var context = LogContext.of(deviceId)) {
            keycloakDeviceClientService.deleteClient(device.getKeycloakInternalId());
        }
        device.setStatus(DeviceStatus.REVOKED);

        // Limpa hot state pra o HotStatePersistenceScheduler não restaurar
        // status=ACTIVE (última telemetria antes/durante revoke) por cima do
        // REVOKED que acabamos de setar. Guard adicional no scheduler
        // (WHERE status <> 'REVOKED') é a rede de segurança.
        hotStateService.evict(deviceId);
        events.publishEvent(new AccessChanged("device revoked"));

        try (var context = LogContext.of(deviceId)) {
            log.info("Device revogado: client apagado do Keycloak, novas conexões serão recusadas");
        }

        return "Device " + deviceId + " revoked successfully.";
    }
}
