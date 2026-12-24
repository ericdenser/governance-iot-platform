package com.eric.governanceApi.governanceApi.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import tools.jackson.databind.ObjectMapper;
import com.eric.governanceApi.governanceApi.shared.security.RoleManager;

// Checks the real regras-acesso.json: which role reaches which route
class RoleManagerTest {

    private final RoleManager roles = new RoleManager(new ObjectMapper());

    @BeforeEach
    void load() {
        roles.loadRules();
    }

    private boolean allowed(String role, String method, String uri) {
        Authentication auth = role == null ? null : new TestingAuthenticationToken("user", "n/a", List.of(() -> role));
        return roles.authorize(() -> auth,
            new RequestAuthorizationContext(new MockHttpServletRequest(method, uri))).isGranted();
    }

    @Test
    void usersReadButOnlyAdminsDeleteDevices() {
        assertTrue(allowed("ROLE_USER", "GET", "/devices/abc"));
        assertFalse(allowed("ROLE_USER", "DELETE", "/devices/abc"));
        assertTrue(allowed("ROLE_ADMIN", "DELETE", "/devices/abc"));
    }

    @Test
    void onlyAdminsChooseTheProvisioningFirmware() {
        assertFalse(allowed("ROLE_USER", "PUT", "/firmware/abc/provisioning"));
        assertTrue(allowed("ROLE_ADMIN", "PUT", "/firmware/abc/provisioning"));
    }

    @Test
    void theMostSpecificRouteWinsOverAWildcard() {
        // "/firmware/deployable" must not fall into "/firmware/*" (which also allows DELETE)
        assertTrue(allowed("ROLE_USER", "GET", "/firmware/deployable"));
        assertFalse(allowed("ROLE_USER", "DELETE", "/firmware/deployable"));
        // "/provisioning/*/pending" is open to users, the generic "/provisioning/**" is admin only
        assertTrue(allowed("ROLE_USER", "DELETE", "/provisioning/abc/pending"));
        assertFalse(allowed("ROLE_USER", "POST", "/provisioning/abc/revoke"));
        assertTrue(allowed("ROLE_ADMIN", "POST", "/provisioning/abc/revoke"));
    }

    @Test
    void usersGenerateFlashPackagesButDoNotRegisterDevicesDirectly() {
        assertTrue(allowed("ROLE_USER", "POST", "/provisioning/generate-package"));
        assertFalse(allowed("ROLE_USER", "POST", "/provisioning/register"));
    }

    @Test
    void onlyAdminsCreateGroupsAndReadTheAuditLog() {
        assertFalse(allowed("ROLE_USER", "POST", "/groups"));
        assertTrue(allowed("ROLE_ADMIN", "POST", "/groups"));
        assertFalse(allowed("ROLE_USER", "GET", "/audit"));
        assertTrue(allowed("ROLE_ADMIN", "GET", "/audit"));
    }

    @Test
    void aRouteOrMethodThatIsNotListedIsBlockedEvenForAdmins() {
        assertFalse(allowed("ROLE_ADMIN", "GET", "/not-a-route"));
        assertFalse(allowed("ROLE_ADMIN", "PATCH", "/devices/abc"));
    }

    @Test
    void aRequestWithoutLoginOrWithAnotherRoleIsBlocked() {
        assertFalse(allowed(null, "GET", "/devices"));
        assertFalse(allowed("ROLE_DEVICE", "GET", "/devices"));
    }

    @Test
    void dataClientsAreAdminOnly() {
        String[][] routes = {
            {"GET", "/data-clients"}, {"POST", "/data-clients"},
            {"GET", "/data-clients/data-x"}, {"DELETE", "/data-clients/data-x"},
            {"PUT", "/data-clients/data-x/groups"}, {"POST", "/data-clients/data-x/rotate-secret"},
        };
        for (String[] r : routes) {
            assertFalse(allowed("ROLE_USER", r[0], r[1]), r[0] + " " + r[1]);
            assertTrue(allowed("ROLE_ADMIN", r[0], r[1]), r[0] + " " + r[1]);
        }
    }

    @Test
    void aDataReaderTokenReachesNothingInTheGovApi() {
        assertFalse(allowed("ROLE_DATA_READER", "GET", "/devices"));
        assertFalse(allowed("ROLE_DATA_READER", "GET", "/devices/abc"));
        assertFalse(allowed("ROLE_DATA_READER", "GET", "/data-clients"));
    }

    @Test
    void anEncodedPathGetsTheSameAnswerAsThePlainOne() {
        String[][] routes = {
            {"GET", "/devices/abc", "/%64evices/abc"}, {"DELETE", "/devices/abc", "/%64evices/abc"},
            {"DELETE", "/firmware/deployable", "/firmware/%64eployable"}, {"GET", "/audit", "/%61udit"},
            {"DELETE", "/provisioning/abc/pending", "/provisioning/abc/%70ending"},
        };
        for (String[] r : routes) {
            for (String role : List.of("ROLE_USER", "ROLE_ADMIN")) {
                assertEquals(allowed(role, r[0], r[1]), allowed(role, r[0], r[2]), role + " " + r[0] + " " + r[2]);
            }
        }
    }
}
