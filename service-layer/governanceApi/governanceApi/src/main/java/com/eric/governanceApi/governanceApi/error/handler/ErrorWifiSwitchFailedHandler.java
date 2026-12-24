package com.eric.governanceApi.governanceApi.error.handler;

import org.springframework.stereotype.Component;

import com.eric.governanceApi.governanceApi.command.service.PendingCommands;
import com.eric.governanceApi.governanceApi.device.service.Devices;
import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.repository.ErrorRecordRepository;

// The device could not move to its backup network and went back
@Component
public class ErrorWifiSwitchFailedHandler extends FailedCommandHandler {

    public ErrorWifiSwitchFailedHandler(Devices devices, ErrorRecordRepository errorRecordRepository, PendingCommands pendingCommands) {
        super(DeviceError.WIFI_SWITCH_FAILED, devices, errorRecordRepository, pendingCommands);
    }
}
