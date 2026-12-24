package com.eric.governanceApi.governanceApi.hardware.domain;

// Binaries an ESP-IDF install package needs besides the firmware, stored once per profile
public enum HardwareFile {
    BOOTLOADER("bootloader", "bootloader.bin"),
    PARTITION_TABLE("partition-table", "partition-table.bin");

    private final String slug;
    private final String fileName;

    HardwareFile(String slug, String fileName) {
        this.slug = slug;
        this.fileName = fileName;
    }

    public String slug() { return slug; }
    public String fileName() { return fileName; }

    // Under platform/: the orphan cleanup of the firmware bucket skips that prefix
    public String keyFor(String profileCode) {
        return "platform/profiles/" + profileCode + "/" + fileName;
    }

    public static HardwareFile fromSlug(String slug) {
        for (HardwareFile f : values()) if (f.slug.equals(slug)) return f;
        throw new IllegalArgumentException("Arquivo desconhecido: " + slug + ". Use bootloader ou partition-table.");
    }
}
