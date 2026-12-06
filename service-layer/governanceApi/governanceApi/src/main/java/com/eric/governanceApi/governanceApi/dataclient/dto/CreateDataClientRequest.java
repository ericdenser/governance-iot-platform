package com.eric.governanceApi.governanceApi.dataclient.dto;

import java.util.List;

// groupIds are group UUIDs (DeviceGroup.groupId)
public record CreateDataClientRequest(String name, List<String> groupIds) {}
