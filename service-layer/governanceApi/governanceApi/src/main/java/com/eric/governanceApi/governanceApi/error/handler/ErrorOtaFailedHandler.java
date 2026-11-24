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
public class ErrorOtaFailedHandler implements ErrorHandlerInterface {

    private final Devices devices;
    private final ErrorRecordRepository errorRecordRepository;
    private final PendingCommands pendingCommands;

    @Override
    public DeviceError handles() { return DeviceError.OTA_FAIL; }

    @Override
    @Transactional
    public void process(DeviceErrorDTO errorDTO) {
        log.info("PROCESSANDO ERRO {} PARA DEVICE ID-> {}", errorDTO.errorCode(), errorDTO.deviceId());

        Instant ts = errorDTO.deviceTimestamp() != null ? errorDTO.deviceTimestamp() : Instant.now();

        if (errorDTO.resolved()) {
            log.info("ERRO {} PARA DEVICE ID-> {} FOI MARCADO COMO RESOLVED", errorDTO.errorCode(), errorDTO.deviceId());
            errorRecordRepository.findLatestByDeviceAndErrorAndStatus(
                errorDTO.deviceId(), DeviceError.OTA_FAIL, ErrorStatus.PENDING
                ).ifPresentOrElse(record -> {
                    record.setStatus(ErrorStatus.FIXED);
                    record.setFixedAt(ts);
                    errorRecordRepository.save(record);
                    log.info("ErrorRecord [{}] marcado como FIXED para device [{}]", record.getId(), errorDTO.deviceId());
                }, () ->
                    log.warn("Nenhum ErrorRecord PENDING de OTA_FAIL encontrado para device [{}]",
                    errorDTO.deviceId())
                );
            return;
        }

        ErrorRecord errorRecord = new ErrorRecord();

        errorRecord.setError(DeviceError.fromCode(errorDTO.errorCode()));
        errorRecord.setReportedAt(ts);
        errorRecord.setMessage(errorDTO.errorMsg());
        errorRecord.setDetails(errorDTO.extra());


        Optional<Device> deviceOptional = devices.find(errorDTO.deviceId());

        if (deviceOptional.isEmpty()) {
            log.warn("Device de ID {} não encontrado.", errorDTO.deviceId());
            errorRecord.setDevice(null);
            errorRecordRepository.save(errorRecord);
            return;
        }

        Device device = deviceOptional.get();
        device.setLastSeen(ts);
        errorRecord.setDevice(device);


        Optional<CommandRecord> pendingCommand = pendingCommands.of(device.getDeviceId());

        if (!pendingCommand.isPresent()) {
            log.warn("Device de ID {} falhou ao executar comando, mas não há comandos PENDING no banco", device.getDeviceId());

            device.commandFinished();
            errorRecordRepository.save(errorRecord);
            return;
        }

        CommandRecord record = pendingCommand.get();
        record.fail(ts, errorDTO.errorMsg());
        device.updateAbandoned();

        log.warn("Device [{}] falhou ao executar OTA — payload: {}", errorDTO.deviceId(), record.getPayload());

        errorRecordRepository.save(errorRecord);
    }
}
