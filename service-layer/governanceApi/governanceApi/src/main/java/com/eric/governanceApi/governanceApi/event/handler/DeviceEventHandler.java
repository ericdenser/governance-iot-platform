package com.eric.governanceApi.governanceApi.event.handler;

import com.eric.governanceApi.governanceApi.event.domain.EventType;
import com.eric.governanceApi.governanceApi.event.dto.DeviceEventWebhookDTO;

public interface DeviceEventHandler {
    
    EventType handles();
    void process(DeviceEventWebhookDTO event);
}
