package com.eric.governanceApi.governanceApi.hardware.dto;

import java.time.Instant;
import java.util.List;

import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFamily;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;

public record HardwareProfileDTO(
    String code,
    String label,
    HardwareFamily family,
    List<String> commands,
    Integer imageChipId,
    Integer elfMachine,
    Integer bootloaderOffset,
    Integer partitionTableOffset,
    Integer nvsOffset,
    Integer nvsSize,
    Integer otadataOffset,
    Integer appOffset,
    Integer fsOffset,
    boolean wifiInPackage,
    double tempHighC,
    boolean active,
    // ESP-IDF only: the install package can be built once both are uploaded
    boolean hasBootloader,
    boolean hasPartitionTable,
    long usage,
    Instant createdAt
) {
    public static HardwareProfileDTO from(HardwareProfile p, boolean hasBootloader, boolean hasPartitionTable, long usage) {
        return new HardwareProfileDTO(p.getCode(), p.getLabel(), p.getFamily(), p.commandList(),
            p.getImageChipId(), p.getElfMachine(), p.getBootloaderOffset(), p.getPartitionTableOffset(),
            p.getNvsOffset(), p.getNvsSize(), p.getOtadataOffset(), p.getAppOffset(), p.getFsOffset(),
            p.isWifiInPackage(), p.getTempHighC(), p.isActive(), hasBootloader, hasPartitionTable, usage,
            p.getCreatedAt());
    }
}
