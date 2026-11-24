package com.eric.governanceApi.governanceApi.firmware.domain;

import com.eric.governanceApi.governanceApi.shared.persistence.AuthoredEntity;

import jakarta.persistence.*;
import org.hibernate.annotations.ColumnDefault;

import com.eric.governanceApi.governanceApi.device.domain.TargetChip;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "firmwares")
@Getter
@Setter
@NoArgsConstructor
public class Firmware extends AuthoredEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "firmware_id", unique = true, nullable = false, updatable = false)
    private String firmwareId;

    @Column(name = "firmware_name", nullable = false)
    private String firmwareName;

    @Column(length = 500)
    private String description;

    // null = platform firmware (ADMIN only); non-null = group-owned firmware
    @Column(name = "owner_group_id")
    private String ownerGroupId;

    private boolean provisioningFirmware = false;

    // O firmware de provisionamento e unico por chip
    @Enumerated(EnumType.STRING)
    @ColumnDefault("'ESP32_S3'")
    @Column(name = "target_chip", nullable = false, length = 20)
    private TargetChip targetChip = TargetChip.ESP32_S3;

    private Instant createdAt = Instant.now();

    @OneToMany(mappedBy = "firmware", cascade = CascadeType.ALL, orphanRemoval = true)
    private List<FirmwareVersion> versions = new ArrayList<>();

    @PrePersist
    private void generateFirmwareId() {
        if (this.firmwareId == null) {
            this.firmwareId = UUID.randomUUID().toString();
        }
    }
}