package com.eric.governanceApi.governanceApi.device.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.eric.governanceApi.governanceApi.device.dto.GenerateFlashPackageRequest;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;

// Wi-Fi values typed by a user end up in the device's NVS and /prov.txt: they must never add lines or fields
class FlashPackageInputTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    private Set<String> invalidFields(String name, String ssid, String pass) {
        Set<ConstraintViolation<GenerateFlashPackageRequest>> v =
            validator.validate(new GenerateFlashPackageRequest(name, ssid, pass, null, null));
        return v.stream().map(c -> c.getPropertyPath().toString()).collect(java.util.stream.Collectors.toSet());
    }

    @Test
    void lineBreaksAndControlCharactersAreRefused() {
        assertEquals(Set.of("wifiPass"), invalidFields("dev", "home", "p\nmqtt_uri,data,string,mqtt://evil"));
        assertEquals(Set.of("wifiSsid"), invalidFields("dev", "home\r\nx", "secret12"));
        assertEquals(Set.of("deviceName"), invalidFields("dev\tx", "home", "secret12"));
    }

    @Test
    void wifiLimitsFollowTheStandard() {
        assertEquals(Set.of("wifiSsid"), invalidFields("dev", "s".repeat(33), "secret12"));
        assertEquals(Set.of("wifiPass"), invalidFields("dev", "home", "p".repeat(65)));
        assertTrue(invalidFields("dev", "s".repeat(32), "p".repeat(64)).isEmpty());
    }

    @Test
    void commasAndQuotesAreValidAndStayInsideOneCsvField() {
        assertTrue(invalidFields("dev", "Casa, 2\"G", "a,b\"c").isEmpty());
        String csv = FlashPackageService.nvsCsv("Casa, 2\"G", "a,b\"c", "tok", "id", "1.0");
        List<String> lines = csv.lines().toList();
        assertEquals(8, lines.size());
        assertTrue(lines.contains("wifi_ssid,data,string,\"Casa, 2\"\"G\""));
        assertTrue(lines.contains("wifi_pass,data,string,\"a,b\"\"c\""));
        assertFalse(csv.contains("mqtt_uri"));
    }
}
