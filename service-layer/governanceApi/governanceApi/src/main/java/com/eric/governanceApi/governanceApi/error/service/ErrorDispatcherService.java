package com.eric.governanceApi.governanceApi.error.service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.domain.ErrorStatus;
import com.eric.governanceApi.governanceApi.device.domain.Device;
import com.eric.governanceApi.governanceApi.error.domain.ErrorRecord;
import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;
import com.eric.governanceApi.governanceApi.error.handler.ErrorHandlerInterface;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class ErrorDispatcherService {
    private final Map<DeviceError, ErrorHandlerInterface> handlers;
    private final Devices devices;
    private final ErrorRecordRepository errorRecordRepository;

    @SuppressWarnings("null")
    public ErrorDispatcherService(List<ErrorHandlerInterface> allHandlers, Devices devices, ErrorRecordRepository errorRecordRepository) {
        this.handlers = allHandlers.stream()
        .collect(Collectors.toMap(ErrorHandlerInterface::handles, h -> h));   

        this.devices = devices;
        this.errorRecordRepository = errorRecordRepository;
    }
    

    public void dispatch(DeviceErrorDTO errorDTO) {
        DeviceError error;

        if (errorDTO.errorCode() == null) {
            log.warn("Error code is null");
            return;
        }
        error = DeviceError.fromCode(errorDTO.errorCode());

        // Mapeou, vemos se existe uma logica de negocio implementada para este erro
        ErrorHandlerInterface handler = handlers.get(error);


        // Se handler for null, apenas registramos o erro
        if (handler == null) {
            log.warn("No handler registered for: {}", error);

            Device device = devices.find(errorDTO.deviceId()).orElse(null);
            if (device == null) {
                log.warn("Device {} not found — skipping ErrorRecord for error {}", errorDTO.deviceId(), error);
                return;
            }

            Instant ts = errorDTO.deviceTimestamp() != null ? errorDTO.deviceTimestamp() : Instant.now();

            // The device reports each failure but tells only once that it is over: closes all of them
            if (errorDTO.resolved()) {
                List<ErrorRecord> open = errorRecordRepository
                    .findByDevice_DeviceIdAndErrorAndStatus(errorDTO.deviceId(), error, ErrorStatus.PENDING);
                if (!open.isEmpty()) {
                    for (ErrorRecord pending : open) {
                        pending.setFixedAt(ts);
                        pending.setStatus(ErrorStatus.FIXED);
                    }
                    errorRecordRepository.saveAll(open);
                    device.setLastSeen(ts);
                    devices.save(device);
                    return;
                }
            }

            log.warn("Saving error record...");

            ErrorRecord errorRecord = new ErrorRecord();
            errorRecord.setError(DeviceError.fromCode(errorDTO.errorCode()));
            errorRecord.setReportedAt(ts);
            errorRecord.setMessage(errorDTO.errorMsg());
            errorRecord.setDetails(errorDTO.extra());
            errorRecord.setDevice(device);

            device.setLastSeen(ts);
            devices.save(device);

            if (errorDTO.resolved()) {
                errorRecord.setFixedAt(ts);
                errorRecord.setStatus(ErrorStatus.FIXED);
            }

            errorRecordRepository.save(errorRecord);
            return;
        }

        handler.process(errorDTO);
    }


}
