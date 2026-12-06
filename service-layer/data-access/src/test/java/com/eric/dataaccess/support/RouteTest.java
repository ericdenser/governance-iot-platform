package com.eric.dataaccess.support;

import java.util.Arrays;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

// Full application over MockMvc; tokens are built in the test, the decoder is never called
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public abstract class RouteTest {

    @Autowired
    protected MockMvc mvc;

    @MockitoBean
    protected JwtDecoder jwtDecoder;

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry r) {
        r.add("spring.data.redis.host", Containers.REDIS::getHost);
        r.add("spring.data.redis.port", () -> Containers.REDIS.getMappedPort(6379));
        r.add("influxdb.url", Containers::influxUrl);
        r.add("influxdb.token", () -> Containers.INFLUX_TOKEN);
    }

    protected static RequestPostProcessor as(String sub, String... roles) {
        return SecurityMockMvcRequestPostProcessors.jwt()
                .jwt(j -> j.subject(sub))
                .authorities(Arrays.stream(roles).map(r -> (GrantedAuthority) new SimpleGrantedAuthority(r)).toList());
    }
}
