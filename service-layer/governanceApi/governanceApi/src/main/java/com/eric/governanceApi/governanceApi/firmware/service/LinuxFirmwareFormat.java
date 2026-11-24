package com.eric.governanceApi.governanceApi.firmware.service;

// Accepted shapes of a Linux firmware file, told apart by the first bytes
public final class LinuxFirmwareFormat {

    private static final int ELF_CLASS_64 = 2;
    private static final int ELF_LITTLE_ENDIAN = 1;
    private static final int EM_AARCH64 = 183;

    private LinuxFirmwareFormat() {}

    // null when accepted, otherwise the reason to show the user
    public static String check(byte[] header, int length) {
        if (length >= 2 && header[0] == '#' && header[1] == '!') return null;
        if (length >= 4 && header[0] == 'P' && header[1] == 'K' && header[2] == 3 && header[3] == 4) return null;

        boolean elf = length >= 20 && header[0] == 0x7F && header[1] == 'E' && header[2] == 'L' && header[3] == 'F';
        if (!elf) {
            return "Formato não reconhecido. Envie um executável Linux ARM64, um script começando com #! "
                 + "ou um zipapp Python (.pyz).";
        }

        int machine = (header[18] & 0xFF) | ((header[19] & 0xFF) << 8);
        if (header[4] != ELF_CLASS_64 || header[5] != ELF_LITTLE_ENDIAN || machine != EM_AARCH64) {
            return "Executável compilado para outra arquitetura. Este hardware exige Linux ARM64 (aarch64).";
        }
        return null;
    }
}
