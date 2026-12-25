package com.eric.governanceApi.governanceApi.event.web;

import org.slf4j.MDC;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.eric.governanceApi.governanceApi.event.dto.DeviceEventWebhookDTO;
import com.eric.governanceApi.governanceApi.shared.web.ApiResponse;
import com.eric.governanceApi.governanceApi.event.dto.EventRegistryResponseDTO;
import com.eric.governanceApi.governanceApi.event.service.DeviceEvents;
import com.eric.governanceApi.governanceApi.event.service.EventDispatcherService;

import java.time.Instant;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping("/events")
public class EventController {
    
    private final DeviceEvents deviceEvents;
    private final EventDispatcherService eventDispatcherService;

    public EventController(EventDispatcherService eventDispatcherService, DeviceEvents deviceEvents) {
        this.deviceEvents = deviceEvents;
        this.eventDispatcherService = eventDispatcherService;
    }

    @PostMapping("/ingest")
    public ResponseEntity<Void> ingestEvent(@RequestHeader("X-Event-Type") String eventTypeHeader,
    @RequestBody DeviceEventWebhookDTO event) {
        MDC.put("device", event.deviceId());
        eventDispatcherService.dispatch(event);
        return ResponseEntity.ok().build();
    }

    @GetMapping
    public ResponseEntity<ApiResponse<Page<EventRegistryResponseDTO>>> listAll(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @PageableDefault(size = 50) Pageable pageable,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(ApiResponse.success(deviceEvents.search(q, type, from, to, pageable), httpRequest.getRequestURI()));
    }


}
