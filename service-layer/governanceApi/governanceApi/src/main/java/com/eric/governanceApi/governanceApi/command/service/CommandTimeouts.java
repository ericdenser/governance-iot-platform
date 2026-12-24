package com.eric.governanceApi.governanceApi.command.service;

import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;

// How long the platform waits for the answer to a command
@Component
public class CommandTimeouts {

    private final long defaultTimeoutS;
    private final int deepSleepCycles;
    private final long deepSleepMarginS;

    public CommandTimeouts(@Value("${app.command.timeout-default-s:300}") long defaultTimeoutS,
                           @Value("${app.command.timeout-deep-sleep-cycles:2}") int deepSleepCycles,
                           @Value("${app.command.timeout-deep-sleep-margin-s:60}") long deepSleepMarginS) {
        this.defaultTimeoutS = defaultTimeoutS;
        this.deepSleepCycles = deepSleepCycles;
        this.deepSleepMarginS = deepSleepMarginS;
    }

    public long secondsFor(CommandRecord command) {
        Device device = command.getTargetDevice();
        FirmwareVersion fw = device == null ? null : device.getFirmwareVersion();
        if (fw == null || !fw.isDeepSleepEnabled() || fw.getDeepSleepIntervalS() == null) return defaultTimeoutS;
        long cycles = (long) fw.getDeepSleepIntervalS() * deepSleepCycles + deepSleepMarginS;
        // the device alone takes over 2 min to give up on a new address and come back
        return command.getCommandType() == DeviceCommands.PLATFORM_SET ? Math.max(defaultTimeoutS, cycles) : cycles;
    }

    public Instant deadlineOf(CommandRecord command) {
        return command.getSentAt() == null ? null : command.getSentAt().plusSeconds(secondsFor(command));
    }
}
