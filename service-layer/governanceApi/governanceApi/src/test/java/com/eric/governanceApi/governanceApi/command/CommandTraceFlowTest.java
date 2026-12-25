package com.eric.governanceApi.governanceApi.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.dto.CommandRequest;
import com.eric.governanceApi.governanceApi.command.service.CommandsService;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.event.handler.DeviceCommandHandler;
import com.eric.governanceApi.governanceApi.shared.web.ApiResponse;
import com.eric.governanceApi.governanceApi.support.Events;
import com.eric.governanceApi.governanceApi.support.FlowTest;

// The device answers in another request; the log line of the end still names the request that asked
@ExtendWith(OutputCaptureExtension.class)
class CommandTraceFlowTest extends FlowTest {

    @Autowired CommandsService commands;
    @Autowired PendingCommands pending;
    @Autowired DeviceCommandHandler completed;

    @AfterEach
    void clearLogContext() {
        MDC.clear();
    }

    @Test
    void theEndOfACommandNamesTheRequestThatAskedForIt(CapturedOutput out) throws Exception {
        Device device = device("greenhouse", DeviceStatus.ACTIVE, "ESP32_S3", null);
        MDC.put("trace", "a1b2c3d4e5f6");
        commands.execute(new CommandRequest(DeviceCommands.REBOOT, List.of(device.getDeviceId()), Map.of()));
        sync();
        assertEquals("a1b2c3d4e5f6", pending.of(device.getDeviceId()).orElseThrow().getTrace());

        MDC.put("trace", "ffffffffffff");
        completed.process(Events.of("DEVICE_COMMAND_COMPLETE", device.getDeviceId()));
        String end = out.getOut().lines().filter(l -> l.contains("Comando REBOOT concluído em ")).findFirst().orElseThrow();
        assertTrue(end.contains("(pedido=a1b2c3d4e5f6)"), end);
        assertTrue(end.contains("device=" + device.getDeviceId() + " cmd=REBOOT"), end);
    }

    @Test
    void theAnswerCarriesTheIdWrittenInTheLog() {
        MDC.put("trace", "a1b2c3d4e5f6");
        assertEquals("a1b2c3d4e5f6", ApiResponse.success("x", "/devices").getTraceId());
        assertEquals("a1b2c3d4e5f6", ApiResponse.error("CODE", "message", "/devices").getTraceId());
    }
}
