package com.eric.governanceApi.governanceApi.command.dto;

import java.util.List;

public record AgentBroadcastResultDTO(
    List<String> publishedTo,
    List<String> failed
) {
    
}
