package com.eric.governanceApi.governanceApi.firmware.service;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.device.domain.TargetChip;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.firmware.repository.FirmwareVersionRepository;

// What other modules may ask about firmware versions
@Component
public class FirmwareVersions {

    private final FirmwareVersionRepository repository;

    public FirmwareVersions(FirmwareVersionRepository repository) {
        this.repository = repository;
    }

    public Optional<FirmwareVersion> find(String versionId) {
        return versionId == null ? Optional.empty() : repository.findByFirmwareVersionId(versionId);
    }

    public Optional<FirmwareVersion> find(String firmwareId, String version) {
        return repository.findByFirmware_FirmwareIdAndVersion(firmwareId, version);
    }

    // Newest version of the provisioning firmware for this hardware
    public Optional<FirmwareVersion> latestProvisioning(TargetChip chip) {
        return repository.findFirstByFirmware_ProvisioningFirmwareTrueAndFirmware_TargetChipOrderByUploadedAtDesc(chip);
    }
}
