package com.eric.bff.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

// Relay of data clients; admin only, decided by the govApi
@RestController
@RequestMapping("/data-clients")
public class DataClientController {

    private final RestClient restClient;

    @Value("${app.gov-api-url}")
    private String govApiUrl;

    public DataClientController(RestClient restClient) {
        this.restClient = restClient;
    }

    @GetMapping
    public ResponseEntity<String> list() {
        return restClient.get().uri(govApiUrl + "/data-clients").retrieve().toEntity(String.class);
    }

    @PostMapping
    public ResponseEntity<String> create(@RequestBody String body) {
        return restClient.post().uri(govApiUrl + "/data-clients")
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toEntity(String.class);
    }

    @GetMapping("/{clientId}")
    public ResponseEntity<String> get(@PathVariable String clientId) {
        return restClient.get().uri(govApiUrl + "/data-clients/{id}", clientId).retrieve().toEntity(String.class);
    }

    @PutMapping("/{clientId}/groups")
    public ResponseEntity<String> updateGroups(@PathVariable String clientId, @RequestBody String body) {
        return restClient.put().uri(govApiUrl + "/data-clients/{id}/groups", clientId)
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().toEntity(String.class);
    }

    @PostMapping("/{clientId}/rotate-secret")
    public ResponseEntity<String> rotateSecret(@PathVariable String clientId) {
        return restClient.post().uri(govApiUrl + "/data-clients/{id}/rotate-secret", clientId)
                .retrieve().toEntity(String.class);
    }

    @DeleteMapping("/{clientId}")
    public ResponseEntity<String> revoke(@PathVariable String clientId) {
        return restClient.delete().uri(govApiUrl + "/data-clients/{id}", clientId).retrieve().toEntity(String.class);
    }
}
