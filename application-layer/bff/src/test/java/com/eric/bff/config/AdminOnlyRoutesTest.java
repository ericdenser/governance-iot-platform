package com.eric.bff.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

import java.net.URI;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.eric.bff.service.UserService;

// User management through the real security chain: whatever way the path is written, a non-admin never reaches Keycloak
@SpringBootTest(properties = {
    "KEYCLOAK_ISSUER_URI=http://localhost:1/realms/test",
    "KEYCLOAK_ADMIN_URL=http://localhost:1/admin/realms/test",
    "BFF_CLIENT_SECRET=test",
    "FRONTEND_URL=http://localhost:1",
    "GOVAPI_URL=http://localhost:1"
})
class AdminOnlyRoutesTest {

    @Autowired WebApplicationContext context;
    @MockitoBean KeycloakAdminClient keycloak;
    @MockitoBean UserService users;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(users.checkUserHasRole(any(), any(), any(), any())).thenReturn(false);
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @ParameterizedTest
    @CsvSource({
        "POST, /users",
        "PUT, /users/u1",
        "DELETE, /users/u1",
        "PUT, /users/u1/reset-password",
        "POST, /%75sers",
        "PUT, /%75sers/u1",
        "DELETE, /u%73ers/u1",
        "PUT, /%75%73%65%72%73/u1/reset-password",
    })
    void nonAdminIsRefused(String method, String path) throws Exception {
        String body = "{\"username\":\"intruder\",\"newPassword\":\"long-enough-1\",\"temporary\":false}";
        int status = mvc.perform(MockMvcRequestBuilders.request(HttpMethod.valueOf(method), URI.create(path))
                .with(oauth2Login()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
            .andReturn().getResponse().getStatus();
        assertEquals(403, status);
        verifyNoInteractions(keycloak);
    }
}
