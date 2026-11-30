package com.eric.governanceApi.governanceApi.hardware.web;

import java.io.IOException;
import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.eric.governanceApi.governanceApi.hardware.dto.HardwareProfileDTO;
import com.eric.governanceApi.governanceApi.hardware.dto.HardwareProfileRequest;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfileService;
import com.eric.governanceApi.governanceApi.shared.web.ApiResponse;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

// Read by every user (selectors); written only by admins (regras-acesso.json)
@RestController
@RequestMapping("/hardware-profiles")
@RequiredArgsConstructor
public class HardwareProfileController {

    private final HardwareProfileService service;

    @GetMapping
    public ResponseEntity<ApiResponse<List<HardwareProfileDTO>>> list(HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success(service.list(), http.getRequestURI()));
    }

    @GetMapping("/{code}")
    public ResponseEntity<ApiResponse<HardwareProfileDTO>> get(@PathVariable String code, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success(service.get(code), http.getRequestURI()));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<HardwareProfileDTO>> create(@Valid @RequestBody HardwareProfileRequest body,
                                                                  HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success(service.create(body), http.getRequestURI()));
    }

    @PutMapping("/{code}")
    public ResponseEntity<ApiResponse<HardwareProfileDTO>> update(@PathVariable String code,
                                                                  @Valid @RequestBody HardwareProfileRequest body,
                                                                  HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success(service.update(code, body), http.getRequestURI()));
    }

    @DeleteMapping("/{code}")
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable String code, HttpServletRequest http) {
        service.delete(code);
        return ResponseEntity.ok(ApiResponse.success(null, http.getRequestURI()));
    }

    // kind: bootloader | partition-table
    @PostMapping(value = "/{code}/files/{kind}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<HardwareProfileDTO>> upload(@PathVariable String code, @PathVariable String kind,
                                                                  @RequestPart("file") MultipartFile file,
                                                                  HttpServletRequest http) throws IOException {
        return ResponseEntity.ok(ApiResponse.success(service.uploadFile(code, kind, file), http.getRequestURI()));
    }
}
