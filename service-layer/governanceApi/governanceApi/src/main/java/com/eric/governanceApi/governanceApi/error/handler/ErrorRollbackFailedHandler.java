package com.eric.governanceApi.governanceApi.error.handler;

import java.time.Instant;
import java.util.Optional;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.command.domain.CommandRecord;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;
import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@Slf4j
@RequiredArgsConstructor
public class ErrorRollbackFailedHandler implements ErrorHandlerInterface {

    private final Devices devices;
    private final ErrorRecordRepository errorRecordRepository;
    private final PendingCommands pendingCommands;

    @Override
    public DeviceError handles() { return DeviceError.FIRMWARE_ROLLBACK_FAILED; }

    @Override
    @Transactional
    public void process(DeviceErrorDTO errorDTO) {

        Instant ts = errorDTO.deviceTimestamp() != null ? errorDTO.deviceTimestamp() : Instant.now();

        ErrorRecord errorRecord = new ErrorRecord();
        errorRecord.setError(DeviceError.fromCode(errorDTO.errorCode()));
        errorRecord.setReportedAt(ts);
        errorRecord.setMessage(errorDTO.errorMsg());
        errorRecord.setDetails(errorDTO.extra());
        errorRecord.setStatus(ErrorStatus.NOT_FIXABLE);

        Optional<Device> deviceOptional = devices.find(errorDTO.deviceId());

        if (deviceOptional.isEmpty()) {
            log.warn("Erro FIRMWARE_ROLLBACK_FAILED ignorado: device não cadastrado");
            errorRecord.setDevice(null);
            errorRecordRepository.save(errorRecord);
            return;
        }

        Device device = deviceOptional.get();
        device.setLastSeen(ts);
        errorRecord.setDevice(device);


        Optional<CommandRecord> pendingCommand = pendingCommands.of(device.getDeviceId());


        if (!pendingCommand.isPresent()) {
            log.warn("Device informou falha no rollback, mas não há comando pendente no banco");

            device.commandFinished();
            errorRecordRepository.save(errorRecord);
            return;
        }

        CommandRecord record = pendingCommand.get();
        record.fail(ts, null);
        device.commandFinished();

        

        errorRecordRepository.save(errorRecord);
    }
}
