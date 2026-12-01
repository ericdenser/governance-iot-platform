package com.eric.bff.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;

// Relay of the hardware catalog; who may write is decided by the govApi (admin only)
@RestController
@RequestMapping("/hardware-profiles")
public class HardwareProfileController {

    private final RestClient restClient;

    @Value("${app.gov-api-url}")
    private String govApiUrl;

    public HardwareProfileController(RestClient restClient) {
        this.restClient = restClient;
    }

    @GetMapping
    public ResponseEntity<String> list() {
        return restClient.get()
                .uri(govApiUrl + "/hardware-profiles")
                .retrieve()
                .toEntity(String.class);
    }

    @GetMapping("/{code}")
    public ResponseEntity<String> get(@PathVariable String code) {
        return restClient.get()
                .uri(govApiUrl + "/hardware-profiles/{code}", code)
                .retrieve()
                .toEntity(String.class);
    }

    @PostMapping
    public ResponseEntity<String> create(@RequestBody String body) {
        return restClient.post()
                .uri(govApiUrl + "/hardware-profiles")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toEntity(String.class);
    }

    @PutMapping("/{code}")
    public ResponseEntity<String> update(@PathVariable String code, @RequestBody String body) {
        return restClient.put()
                .uri(govApiUrl + "/hardware-profiles/{code}", code)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .toEntity(String.class);
    }

    @DeleteMapping("/{code}")
    public ResponseEntity<String> delete(@PathVariable String code) {
        return restClient.delete()
                .uri(govApiUrl + "/hardware-profiles/{code}", code)
                .retrieve()
                .toEntity(String.class);
    }

    // kind: bootloader | partition-table
    @PostMapping(value = "/{code}/files/{kind}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> upload(@PathVariable String code, @PathVariable String kind,
                                         @RequestPart("file") MultipartFile file) {
        MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
        parts.add("file", file.getResource());

        return restClient.post()
                .uri(govApiUrl + "/hardware-profiles/{code}/files/{kind}", code, kind)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(parts)
                .retrieve()
                .toEntity(String.class);
    }
}
