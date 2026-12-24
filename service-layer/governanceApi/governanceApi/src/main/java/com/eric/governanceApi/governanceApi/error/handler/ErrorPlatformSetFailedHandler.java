package com.eric.governanceApi.governanceApi.error.handler;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;

// The device got no token or no broker at the new address and went back to the old one
@Component
public class ErrorPlatformSetFailedHandler extends FailedCommandHandler {

    public ErrorPlatformSetFailedHandler(Devices devices, ErrorRecordRepository errorRecordRepository, PendingCommands pendingCommands) {
        super(DeviceError.PLATFORM_SET_FAILED, devices, errorRecordRepository, pendingCommands);
    }
}
