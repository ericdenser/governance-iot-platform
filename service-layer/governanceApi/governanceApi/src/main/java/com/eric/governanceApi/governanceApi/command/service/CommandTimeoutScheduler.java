package com.eric.governanceApi.governanceApi.command.service;

import java.time.Instant;
import java.util.List;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.command.domain.CommandStatus;
import com.eric.governanceApi.governanceApi.device.domain.DeviceStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.command.repository.CommandRecordRepository;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class CommandTimeoutScheduler {

    private final CommandRecordRepository commandRecordRepository;

    private final CommandTimeouts timeouts;

    // short, because the screens show the countdown
    @Scheduled(fixedDelay = 10000)
    @Transactional
    public void processCommandTimeouts() {
        List<CommandRecord> pending = commandRecordRepository.findByStatus(CommandStatus.PENDING);
        if (pending.isEmpty()) return;

        Instant now = Instant.now();

        for (CommandRecord command : pending) {
            Instant deadline = timeouts.deadlineOf(command);
            if (deadline == null || now.isBefore(deadline)) continue;
            long timeoutS = timeouts.secondsFor(command);

            command.timeOut(now,
                "Timeout atingido: o dispositivo não respondeu em " + timeoutS + "s."
                + (command.getCommandType() == DeviceCommands.PLATFORM_SET
                    ? " Ele pode ter migrado: confira na plataforma nova." : ""));

            Device device = command.getTargetDevice();
            if (device != null) {
                if (device.getStatus() == DeviceStatus.COMMAND_PENDING) {
                    device.setStatus(DeviceStatus.ACTIVE);
                }

                if (command.getCommandType() == DeviceCommands.UPDATE
                    && device.getAttemptedFirmwareVersion() != null) {
                    device.setAttemptedFirmwareVersion(null);
                }
            }
        }
    }
}
