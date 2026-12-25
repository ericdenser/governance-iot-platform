package com.eric.governanceApi.governanceApi.error;

import org.springframework.context.annotation.Import;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import com.eric.governanceApi.governanceApi.error.service.ErrorDispatcherService;
import com.eric.governanceApi.governanceApi.support.FlowTest;

@Import(ErrorDispatcherService.class)
@ExtendWith(OutputCaptureExtension.class)
class DeviceErrorLogFlowTest extends FlowTest {

    @Autowired ErrorDispatcherService dispatcher;
    @Autowired ErrorRecordRepository errors;

    private DeviceErrorDTO report(Device device, boolean resolved, String extra) {
        return new DeviceErrorDTO(device.getDeviceId(), "AA:BB", "1.0", "wifi",
            String.valueOf(DeviceError.WIFI_ON_BACKUP.ordinal()), "main network failed", "WifiManager", extra, resolved, Instant.now());
    }

    @Test
    void anErrorAndItsEndAreOneLineEach(CapturedOutput out) {
        Device device = device("greenhouse", DeviceStatus.ACTIVE, "ESP32_S3", null);
        dispatcher.dispatch(report(device, false, "{\"ssid\":\"b\"}"));
        sync();
        dispatcher.dispatch(report(device, true, null));

        assertEquals(1, out.getOut().lines().filter(l -> l.contains(" WARN ")
            && l.contains("Erro do device WIFI_ON_BACKUP: main network failed")).count(), out.getOut());
        assertEquals(1, out.getOut().lines().filter(l -> l.contains("Erro do device WIFI_ON_BACKUP resolvido")).count());
    }

    // The firmware does not limit this field; the column holds 500
    @Test
    void longDetailsAreCutInsteadOfLosingTheError() {
        Device device = device("greenhouse", DeviceStatus.ACTIVE, "ESP32_S3", null);
        dispatcher.dispatch(report(device, false, "x".repeat(900)));
        sync();

        ErrorRecord saved = errors.findAll().getFirst();
        assertEquals(500, saved.getDetails().length());
        assertTrue(saved.getDetails().startsWith("xxx"));
    }
}
