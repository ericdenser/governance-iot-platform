package com.eric.governanceApi.governanceApi.hardware.domain;

// Binaries an ESP-IDF install package needs besides the firmware, stored once per profile
public enum HardwareFile {
    BOOTLOADER("bootloader", "bootloader.bin", "platform/bootloader.bin"),
    PARTITION_TABLE("partition-table", "partition-table.bin", "platform/partition-table.bin");

    private final String slug;
    private final String fileName;
    private final String legacyKey;

    HardwareFile(String slug, String fileName, String legacyKey) {
        this.slug = slug;
        this.fileName = fileName;
        this.legacyKey = legacyKey;
    }

    public String slug() { return slug; }
    public String fileName() { return fileName; }

    // Under platform/: the orphan cleanup of the firmware bucket skips that prefix
    public String keyFor(String profileCode) {
        return "platform/profiles/" + profileCode + "/" + fileName;
    }

    // Where the ESP32-S3 files lived before profiles existed
    public String legacyKey() { return legacyKey; }

    public static HardwareFile fromSlug(String slug) {
        for (HardwareFile f : values()) if (f.slug.equals(slug)) return f;
        throw new IllegalArgumentException("Arquivo desconhecido: " + slug + ". Use bootloader ou partition-table.");
    }
}
