package com.eric.governanceApi.governanceApi.device.web;

import org.slf4j.MDC;
import com.eric.governanceApi.governanceApi.device.domain.ProvisioningToken;
import com.eric.governanceApi.governanceApi.device.dto.DeviceRegistrationRequest;
import com.eric.governanceApi.governanceApi.device.dto.GenerateFlashPackageRequest;
import com.eric.governanceApi.governanceApi.device.dto.RegisterDeviceRequest;
import com.eric.governanceApi.governanceApi.shared.web.ApiResponse;
import com.eric.governanceApi.governanceApi.device.dto.DeviceCredentialsDTO;
import com.eric.governanceApi.governanceApi.device.dto.PendingDeviceDTO;
import com.eric.governanceApi.governanceApi.device.service.DeviceProvisioningService;
import com.eric.governanceApi.governanceApi.device.service.DeviceRevokeService;
import com.eric.governanceApi.governanceApi.device.service.FlashPackageService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/provisioning")
public class DeviceProvisioningController {

    private final DeviceProvisioningService provisioningService;
    private final DeviceRevokeService deviceRevokeService;
    private final FlashPackageService flashPackageService;

    public DeviceProvisioningController(DeviceProvisioningService provisioningService,
                                        DeviceRevokeService deviceRevokeService,
                                        FlashPackageService flashPackageService) {
        this.provisioningService = provisioningService;
        this.deviceRevokeService = deviceRevokeService;
        this.flashPackageService = flashPackageService;
    }


    // Antigo endpoint para fluxo de provisioning (token via wifi_ap)
    @PostMapping("/register")
    public ResponseEntity<ApiResponse<Map<String, String>>> registerDevice(
            @Valid @RequestBody RegisterDeviceRequest deviceRequest,
            HttpServletRequest httpRequest) {
        
        ProvisioningToken token = provisioningService.registerDevice(deviceRequest);
        Map<String, String> data = Map.of("token", token.getToken());
        
        return ResponseEntity.ok(ApiResponse.success(data, httpRequest.getRequestURI()));
    }

    // Endpoint destinado ao esp na fase de provisioning
    @PostMapping("/activate")
    public ResponseEntity<ApiResponse<DeviceCredentialsDTO>> activateDevice(@Valid @RequestBody DeviceRegistrationRequest request, HttpServletRequest httpRequest) {
       
        // public route: only something that looks like an id goes to the log field
        String deviceId = request.getDeviceId();
        MDC.put("device", deviceId != null && deviceId.matches("[A-Za-z0-9-]{1,64}") ? deviceId : "?");
        DeviceCredentialsDTO credentials;
        try {
            credentials = provisioningService.processDeviceRegistration(request);
        } catch (RuntimeException e) {
            log.warn("Provisionamento: ativação recusada: {}", e.getMessage());
            throw e;
        }

        return ResponseEntity.ok(ApiResponse.success(credentials, httpRequest.getRequestURI()));
    }

    @GetMapping("/pending")
    public ResponseEntity<ApiResponse<List<PendingDeviceDTO>>> listPending(HttpServletRequest httpRequest) {
        return ResponseEntity.ok(ApiResponse.success(provisioningService.listPending(), httpRequest.getRequestURI()));
    }

    // Removes a device that never activated, with its token
    @DeleteMapping("/{deviceId}/pending")
    public ResponseEntity<Void> discardPending(@PathVariable String deviceId) {
        provisioningService.discardPending(deviceId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{deviceId}/revoke")
    public ResponseEntity<ApiResponse<String>> revokeDevice(@PathVariable String deviceId, HttpServletRequest httpRequest) throws Exception {
        String msg = deviceRevokeService.revokeDevice(deviceId);
        return ResponseEntity.ok(ApiResponse.success(msg, httpRequest.getRequestURI()));
    }

    @PostMapping("/generate-package")   
    public ResponseEntity<byte[]> generateFlashPackage(@Valid @RequestBody GenerateFlashPackageRequest request) throws IOException {
        FlashPackageService.GeneratedPackage pkg = flashPackageService.generatePackage(request);
        String filename = "flash_package_" + request.deviceName().replaceAll("[^a-zA-Z0-9_-]", "_") + ".zip";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .header("X-Device-Id", pkg.deviceId())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(pkg.zip());
    }


}