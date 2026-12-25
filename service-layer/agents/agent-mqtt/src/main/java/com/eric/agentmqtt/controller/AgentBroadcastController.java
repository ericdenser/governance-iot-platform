package com.eric.agentmqtt.controller;

import com.eric.agentmqtt.model.AgentBroadcastRequest;
import com.eric.agentmqtt.model.AgentBroadcastResult;
import com.eric.agentmqtt.service.AgentBroadcastService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/agent")
public class AgentBroadcastController {

    private final AgentBroadcastService broadcastService;

    public AgentBroadcastController(AgentBroadcastService broadcastService) {
        this.broadcastService = broadcastService;
    }

    @PostMapping("/broadcast")
    public ResponseEntity<AgentBroadcastResult> broadcast(
            @Valid @RequestBody AgentBroadcastRequest request) {


        return ResponseEntity.ok(broadcastService.broadcast(request));
    }
}
