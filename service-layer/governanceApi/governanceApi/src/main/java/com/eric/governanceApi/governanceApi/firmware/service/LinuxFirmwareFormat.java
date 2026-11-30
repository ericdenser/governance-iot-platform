package com.eric.governanceApi.governanceApi.firmware.service;

// Accepted shapes of a Linux firmware file, told apart by the first bytes
public final class LinuxFirmwareFormat {

    private static final int ELF_LITTLE_ENDIAN = 1;

    private static final java.util.Map<Integer, String> MACHINES = java.util.Map.of(
        183, "ARM64 (aarch64)", 62, "x86_64", 40, "ARM 32 bits", 3, "x86 32 bits", 243, "RISC-V");

    private LinuxFirmwareFormat() {}

    public static String machineName(int machine) {
        return MACHINES.getOrDefault(machine, "e_machine " + machine);
    }

    // null when accepted, otherwise the reason to show the user; elfMachine null = any architecture
    public static String check(byte[] header, int length, Integer elfMachine) {
        if (length >= 2 && header[0] == '#' && header[1] == '!') return null;
        if (length >= 4 && header[0] == 'P' && header[1] == 'K' && header[2] == 3 && header[3] == 4) return null;

        boolean elf = length >= 20 && header[0] == 0x7F && header[1] == 'E' && header[2] == 'L' && header[3] == 'F';
        if (!elf) {
            return "Formato não reconhecido. Envie um executável Linux, um script começando com #! "
                 + "ou um zipapp Python (.pyz).";
        }
        if (header[5] != ELF_LITTLE_ENDIAN) {
            return "Executável big-endian não suportado.";
        }

        int machine = (header[18] & 0xFF) | ((header[19] & 0xFF) << 8);
        if (elfMachine != null && machine != elfMachine) {
            return "Executável compilado para " + machineName(machine) + ". Este hardware exige "
                 + machineName(elfMachine) + ".";
        }
        return null;
    }
}
