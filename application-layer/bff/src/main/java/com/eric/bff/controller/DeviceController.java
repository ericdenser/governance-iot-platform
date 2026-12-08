package com.eric.bff.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

@RestController
@RequestMapping("/devices")
public class DeviceController {

    private final RestClient restClient;

    @Value("${app.gov-api-url}")
    private String govApiUrl;

    public DeviceController(RestClient restClient) {
        this.restClient = restClient;
    }

    @GetMapping
    public ResponseEntity<String> listAll(HttpServletRequest request) {
        return restClient.get()
                .uri(java.net.URI.create(govApiUrl + "/devices" + queryString(request))) // already encoded by the browser
                .retrieve()
                .toEntity(String.class);
    }

    @GetMapping("/map-positions")
    public ResponseEntity<String> listMapPositions() {
        return restClient.get()
                .uri(govApiUrl + "/devices/map-positions")
                .retrieve()
                .toEntity(String.class);
    }

    @GetMapping("/{deviceId}")
    public ResponseEntity<String> getDevice(@PathVariable String deviceId) {
        return restClient.get()
                .uri(govApiUrl + "/devices/" + deviceId)
                .retrieve()
                .toEntity(String.class);
    }

    @GetMapping("/{deviceId}/commands")
    public ResponseEntity<String> getCommands(@PathVariable String deviceId, HttpServletRequest request) {
        return restClient.get()
                .uri(govApiUrl + "/devices/" + deviceId + "/commands" + queryString(request))
                .retrieve()
                .toEntity(String.class);
    }

    @GetMapping("/{deviceId}/errors")
    public ResponseEntity<String> getErrors(@PathVariable String deviceId, HttpServletRequest request) {
        return restClient.get()
                .uri(govApiUrl + "/devices/" + deviceId + "/errors" + queryString(request))
                .retrieve()
                .toEntity(String.class);
    }

    @GetMapping("/{deviceId}/events")
    public ResponseEntity<String> getEvents(@PathVariable String deviceId, HttpServletRequest request) {
        return restClient.get()
                .uri(govApiUrl + "/devices/" + deviceId + "/events" + queryString(request))
                .retrieve()
                .toEntity(String.class);
    }

    @GetMapping("/{deviceId}/certificate")
    public ResponseEntity<String> getCertificate(@PathVariable String deviceId) {
        return restClient.get()
                .uri(govApiUrl + "/devices/" + deviceId + "/certificate")
                .retrieve()
                .toEntity(String.class);
    }


    // PROVISIONING ==================================

    @PostMapping("/register")
    public ResponseEntity<String> registerDevice(@RequestBody String body) {
        return restClient.post()
                .uri(govApiUrl + "/provisioning/register")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toEntity(String.class);
    }

    @PostMapping("/{deviceId}/revoke")
    public ResponseEntity<String> revokeDevice(@PathVariable String deviceId) {
        return restClient.post()
                .uri(govApiUrl + "/provisioning/" + deviceId + "/revoke")
                .retrieve()
                .toEntity(String.class);
    }

    @DeleteMapping("/{deviceId}")
    public ResponseEntity<String> deleteVersion(@PathVariable String deviceId) {
        return restClient.delete()
                .uri(govApiUrl + "/devices/" + deviceId)
                .retrieve()
                .toEntity(String.class);
    }

    @PostMapping("/generate-package")
    public ResponseEntity<byte[]> generateFlashPackage(@RequestBody String body) {
        ResponseEntity<byte[]> upstream = restClient.post()
                .uri(govApiUrl + "/provisioning/generate-package")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toEntity(byte[].class);

        String disposition = upstream.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
        // SPA uses the device id to follow the activation
        String deviceId = upstream.getHeaders().getFirst("X-Device-Id");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition != null ? disposition : "attachment; filename=\"flash_package.zip\"")
                .header("X-Device-Id", deviceId != null ? deviceId : "")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(upstream.getBody());
    }

    @GetMapping("/pending")
    public ResponseEntity<String> listPending() {
        return restClient.get()
                .uri(govApiUrl + "/provisioning/pending")
                .retrieve()
                .toEntity(String.class);
    }

    @DeleteMapping("/{deviceId}/pending")
    public ResponseEntity<Void> discardPending(@PathVariable String deviceId) {
        restClient.delete()
                .uri(govApiUrl + "/provisioning/" + deviceId + "/pending")
                .retrieve()
                .toBodilessEntity();
        return ResponseEntity.noContent().build();
    }

    private String queryString(HttpServletRequest request) {
        String qs = request.getQueryString();
        return qs != null ? "?" + qs : "";
    }
}
