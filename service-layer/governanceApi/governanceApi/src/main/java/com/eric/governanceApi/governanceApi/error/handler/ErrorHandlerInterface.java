package com.eric.governanceApi.governanceApi.error.handler;

import com.eric.governanceApi.governanceApi.error.domain.DeviceError;
import com.eric.governanceApi.governanceApi.error.dto.DeviceErrorDTO;

public interface ErrorHandlerInterface {
    DeviceError handles();
    void process(DeviceErrorDTO errorDTO);
}
