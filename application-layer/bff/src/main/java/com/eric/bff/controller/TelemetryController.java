package com.eric.bff.controller;

import java.time.Clock;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

// Chart history from data-access with the user's token; data-access checks the scope (404 outside it)
@RestController
@RequestMapping("/telemetry")
public class TelemetryController {

    private final RestClient restClient;
    private final String dataAccessUrl;
    private final Clock clock;

    @Autowired
    public TelemetryController(RestClient restClient, @Value("${app.data-access-url}") String dataAccessUrl) {
        this(restClient, dataAccessUrl, Clock.systemUTC());
    }

    TelemetryController(RestClient restClient, String dataAccessUrl, Clock clock) {
        this.restClient = restClient;
        this.dataAccessUrl = dataAccessUrl;
        this.clock = clock;
    }

    // Upstream 400/404/429/503 reach the SPA through GlobalExceptionHandler
    @GetMapping("/{deviceId}")
    public ResponseEntity<String> getSeries(
            @PathVariable String deviceId,
            @RequestParam(defaultValue = "60") int minutes,
            @RequestParam(defaultValue = "1m") String resolution) {
        return getSeriesOfMany(deviceId, minutes, resolution);
    }

    // Every selected device in one data-access query (comma-separated ids)
    @GetMapping
    public ResponseEntity<String> getSeriesOfMany(
            @RequestParam String devices,
            @RequestParam(defaultValue = "60") int minutes,
            @RequestParam(defaultValue = "1m") String resolution) {
        if (minutes < 1 || minutes > 1440) return ResponseEntity.badRequest().build();
        Instant to = Instant.now(clock);
        Instant from = to.minusSeconds(minutes * 60L);
        return restClient.get()
                .uri(dataAccessUrl + "/data/v1/telemetry?devices={d}&from={f}&to={t}&every={e}&fn=mean",
                        devices, from.toString(), to.toString(), resolution)
                .retrieve()
                .toEntity(String.class);
    }
}
