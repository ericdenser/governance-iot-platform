package com.eric.governanceApi.governanceApi.dataclient.web;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.eric.governanceApi.governanceApi.dataclient.dto.CreateDataClientRequest;
import com.eric.governanceApi.governanceApi.dataclient.dto.DataClientCreatedDTO;
import com.eric.governanceApi.governanceApi.dataclient.dto.DataClientDTO;
import com.eric.governanceApi.governanceApi.dataclient.dto.DataClientSecretDTO;
import com.eric.governanceApi.governanceApi.dataclient.dto.UpdateDataClientGroupsRequest;
import com.eric.governanceApi.governanceApi.dataclient.service.DataClientService;
import com.eric.governanceApi.governanceApi.shared.web.ApiResponse;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;

// Admin only (regras-acesso.json)
@RestController
@RequestMapping("/data-clients")
@RequiredArgsConstructor
public class DataClientController {

    private final DataClientService service;

    @PostMapping
    public ResponseEntity<ApiResponse<DataClientCreatedDTO>> create(@RequestBody CreateDataClientRequest body,
                                                                    HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(service.create(body), http.getRequestURI()));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<DataClientDTO>>> list(HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success(service.list(), http.getRequestURI()));
    }

    @GetMapping("/{clientId}")
    public ResponseEntity<ApiResponse<DataClientDTO>> get(@PathVariable String clientId, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success(service.get(clientId), http.getRequestURI()));
    }

    @PutMapping("/{clientId}/groups")
    public ResponseEntity<ApiResponse<DataClientDTO>> updateGroups(@PathVariable String clientId,
                                                                   @RequestBody UpdateDataClientGroupsRequest body,
                                                                   HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success(service.updateGroups(clientId, body.groupIds()), http.getRequestURI()));
    }

    @PostMapping("/{clientId}/rotate-secret")
    public ResponseEntity<ApiResponse<DataClientSecretDTO>> rotateSecret(@PathVariable String clientId, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success(service.rotateSecret(clientId), http.getRequestURI()));
    }

    @DeleteMapping("/{clientId}")
    public ResponseEntity<Void> revoke(@PathVariable String clientId) {
        service.revoke(clientId);
        return ResponseEntity.noContent().build();
    }
}
