package com.eric.governanceApi.governanceApi.firmware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.firmware.service.FirmwareManifestReader;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareManifestReader.SensorInfo;
import com.eric.governanceApi.governanceApi.firmware.service.LinuxFirmwareFormat;

class LinuxFirmwareFormatTest {

    private static byte[] elf(int elfClass, int machine) {
        byte[] h = new byte[20];
        h[0] = 0x7F; h[1] = 'E'; h[2] = 'L'; h[3] = 'F';
        h[4] = (byte) elfClass;
        h[5] = 1;
        h[18] = (byte) (machine & 0xFF);
        h[19] = (byte) (machine >> 8);
        return h;
    }

    private static String check(byte[] bytes) {
        return LinuxFirmwareFormat.check(bytes, bytes.length, 183);
    }

    @Test
    void acceptsScriptZipappAndArm64Elf() {
        assertNull(check("#!/usr/bin/env python3\nprint(1)\n".getBytes(StandardCharsets.US_ASCII)));
        assertNull(check(new byte[] { 'P', 'K', 3, 4, 0, 0 }));
        assertNull(check(elf(2, 183)));
    }

    @Test
    void refusesOtherArchitectures() {
        assertNotNull(check(elf(2, 62)));   // x86-64
        assertNotNull(check(elf(1, 40)));   // 32-bit ARM
    }

    @Test
    void theArchitectureComesFromTheHardwareProfile() {
        assertNull(LinuxFirmwareFormat.check(elf(2, 62), 20, 62));     // x86-64 profile
        assertNotNull(LinuxFirmwareFormat.check(elf(2, 183), 20, 62));
        assertNull(LinuxFirmwareFormat.check(elf(2, 62), 20, null));   // profile without a restriction
    }

    @Test
    void refusesEspImageAndPlainText() {
        assertNotNull(check(new byte[] { (byte) 0xE9, 5, 2, 0x20, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 }));
        assertNotNull(check("print('no shebang')\n".getBytes(StandardCharsets.US_ASCII)));
        assertNotNull(check(new byte[] { 0x7F, 'E', 'L', 'F' }));
    }

    @Test
    void scriptDeclaresSensorsInACommentLine() {
        String script = """
                #!/usr/bin/env python3
                # GOVSENSOR:{"code":"dht22","pins":{"DATA":4},"metrics":["temp_c","humidity"]}
                import time
                print("{}")
                """;
        List<SensorInfo> s = FirmwareManifestReader.read(script.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, s.size());
        assertEquals("dht22", s.get(0).code());
        assertEquals(4, s.get(0).pins().get("DATA"));
        assertEquals(List.of("temp_c", "humidity"), s.get(0).metrics());
    }
}
