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
            validator.validate(new GenerateFlashPackageRequest(name, ssid, pass, null, null, null, null));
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
        String csv = FlashPackageService.nvsCsv("Casa, 2\"G", "a,b\"c", null, null, "tok", "id", "1.0", "");
        List<String> lines = csv.lines().toList();
        assertEquals(8, lines.size());
        assertTrue(lines.contains("wifi_ssid,data,string,\"Casa, 2\"\"G\""));
        assertTrue(lines.contains("wifi_pass,data,string,\"a,b\"\"c\""));
        assertFalse(csv.contains("mqtt_uri"));
    }

    @Test
    void nvsCsvWithBackup() {
        String csv = FlashPackageService.nvsCsv("lab", "secret12", "spare, 2", "12345678", "tok", "id", "1.0", "");
        List<String> lines = csv.lines().toList();
        assertEquals(10, lines.size());
        assertTrue(lines.contains("wifi2_ssid,data,string,\"spare, 2\""));
        assertTrue(lines.contains("wifi2_pass,data,string,\"12345678\""));
    }

    @Test
    void nvsCsvCarriesThePlatformAddress() {
        String csv = FlashPackageService.nvsCsv("lab", "secret12", null, null, "tok", "id", "1.0",
            FlashPackageService.platformLines("mqtt://10.0.0.5:1883", "http://10.0.0.5:8080/", "IOT-REALM", "http://10.0.0.5:5173"));
        List<String> lines = csv.lines().toList();
        assertEquals(12, lines.size());
        int mainStore = lines.indexOf("main_store,namespace,,");
        for (String line : List.of("plat_mqtt,data,string,\"mqtt://10.0.0.5:1883\"", "plat_kc,data,string,\"http://10.0.0.5:8080\"",
                "plat_realm,data,string,\"IOT-REALM\"", "plat_api,data,string,\"http://10.0.0.5:5173\"")) {
            int at = lines.indexOf(line);
            assertTrue(at > 0 && at < mainStore, line);
        }
    }

    @Test
    void anIncompletePlatformAddressIsLeftOut() {
        assertEquals("", FlashPackageService.platformLines("mqtt://10.0.0.5:1883", "", "IOT-REALM", "http://10.0.0.5:5173"));
    }

    @Test
    void nvsCsvWithoutBackup() {
        String csv = FlashPackageService.nvsCsv("lab", "secret12", "", null, "tok", "id", "1.0", "");
        assertFalse(csv.contains("wifi2_"));
    }

    @Test
    void backupNetworkHasTheSameLimits() {
        assertFalse(validator.validate(new GenerateFlashPackageRequest("dev", "lab", "p", null, null,
            "s".repeat(33), null)).isEmpty());
        assertFalse(validator.validate(new GenerateFlashPackageRequest("dev", "lab", "p", null, null,
            "a\nb", null)).isEmpty());
        assertTrue(validator.validate(new GenerateFlashPackageRequest("dev", "lab", "p", null, null,
            "spare", "12345678")).isEmpty());
    }
}
