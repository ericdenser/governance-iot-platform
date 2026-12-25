package com.eric.governanceApi.governanceApi.device.service;

import com.eric.governanceApi.governanceApi.shared.web.LogContext;
import java.time.Instant;
import java.util.List;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.ProvisioningToken;
import com.eric.governanceApi.governanceApi.device.repository.DeviceRepository;
import com.eric.governanceApi.governanceApi.device.repository.ProvisioningTokenRepository;
import com.eric.governanceApi.governanceApi.group.service.Groups;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@Slf4j
@RequiredArgsConstructor
public class PendingDeviceCleanupScheduler {

    private final ProvisioningTokenRepository tokenRepository;
    private final DeviceRepository deviceRepository;
    private final Groups groups;

    // Roda a cada 5 minutos. Remove devices criados no generate-package cujo token
    // expirou sem que o ESP32 tenha completado o provisioning (status ainda PENDING).
    @Scheduled(fixedDelayString = "${provisioning.cleanup-interval-ms:300000}")
    @Transactional
    public void cleanupExpiredPendingDevices() {
        List<ProvisioningToken> expired = tokenRepository.findByExpBeforeAndUsedFalse(Instant.now());

        if (expired.isEmpty()) return;


        for (ProvisioningToken token : expired) {
            Device device = token.getDevice();
            if (device == null) continue;

            if (device.getStatus() != DeviceStatus.PENDING) {
                // Device avançou de estado por outro caminho — não remover.
                continue;
            }

            try (var context = LogContext.of(device.getDeviceId())) {
                log.warn("Provisionamento: device '{}' não ativou no prazo e foi removido", device.getName());
            }

            groups.removeDevice(device.getId());

            deviceRepository.delete(device);
        }
    }
}
