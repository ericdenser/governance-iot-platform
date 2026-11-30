package com.eric.governanceApi.governanceApi.hardware.domain;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import com.eric.governanceApi.governanceApi.shared.persistence.AuthoredEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

// A concrete hardware type (ESP32-S3, Raspberry Pi...); its code is what devices and firmwares store
@Entity
@Table(name = "hardware_profiles")
@Getter
@Setter
@NoArgsConstructor
public class HardwareProfile extends AuthoredEntity {

    @Id
    @Column(length = 32)
    private String code;

    @Column(nullable = false, length = 64)
    private String label;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private HardwareFamily family;

    // Comma separated DeviceCommands the firmware of this hardware implements
    @Column(nullable = false, length = 128)
    private String commands;

    // ESP-IDF: chip id in the image header; LINUX: ELF e_machine of the agent
    @Column(name = "image_chip_id")
    private Integer imageChipId;

    @Column(name = "elf_machine")
    private Integer elfMachine;

    // Flash layout of the install package (ESP-IDF), and the file system offset (ESP8266)
    @Column(name = "bootloader_offset")
    private Integer bootloaderOffset;

    @Column(name = "partition_table_offset")
    private Integer partitionTableOffset;

    @Column(name = "nvs_offset")
    private Integer nvsOffset;

    @Column(name = "nvs_size")
    private Integer nvsSize;

    @Column(name = "otadata_offset")
    private Integer otadataOffset;

    @Column(name = "app_offset")
    private Integer appOffset;

    @Column(name = "fs_offset")
    private Integer fsOffset;

    // The package carries the WiFi credentials (a Linux board uses the system network)
    @Column(name = "wifi_in_package", nullable = false)
    private boolean wifiInPackage;

    // Above this the device health goes to WARNING (HIGH_TEMP)
    @Column(name = "temp_high_c", nullable = false)
    private double tempHighC = 70;

    // Inactive: kept for the devices and firmwares that use it, not offered for new ones
    @Column(nullable = false)
    private boolean active = true;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    public List<String> commandList() {
        return Arrays.stream(commands.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    public boolean supports(String command) {
        return commandList().contains(command);
    }

    public boolean isLinux() {
        return family == HardwareFamily.LINUX;
    }
}
