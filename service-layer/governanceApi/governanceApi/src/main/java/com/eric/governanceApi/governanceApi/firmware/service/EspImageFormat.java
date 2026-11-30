package com.eric.governanceApi.governanceApi.firmware.service;

import java.util.Map;

// Target chip written by ESP-IDF in the app image header (esp_image_header_t.chip_id, bytes 12-13)
public final class EspImageFormat {

    public static final int HEADER_BYTES = 16;

    private static final Map<Integer, String> CHIPS = Map.of(
        0, "ESP32", 2, "ESP32-S2", 5, "ESP32-C3", 9, "ESP32-S3",
        12, "ESP32-C2", 13, "ESP32-C6", 16, "ESP32-H2", 18, "ESP32-P4");

    private EspImageFormat() {}

    public static int chipId(byte[] header) {
        return (header[12] & 0xFF) | ((header[13] & 0xFF) << 8);
    }

    public static String chipName(int chipId) {
        return CHIPS.getOrDefault(chipId, "chip id " + chipId);
    }

    // null when the image was built for the expected chip, otherwise the reason to show the user
    public static String checkChip(byte[] header, int length, int expectedChipId, String hardwareLabel) {
        if (length < HEADER_BYTES) return "Arquivo curto demais.";
        int actual = chipId(header);
        if (actual == expectedChipId) return null;
        return "Binário compilado para " + chipName(actual) + ", mas este hardware (" + hardwareLabel
             + ") espera " + chipName(expectedChipId) + ".";
    }
}
