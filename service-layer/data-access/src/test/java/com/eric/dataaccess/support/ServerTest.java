package com.eric.dataaccess.support;

import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// Real HTTP server for streaming routes; a token "tok-<sub>" decodes to that subject with ROLE_USER
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class ServerTest {

    @LocalServerPort
    protected int port;

    @MockitoBean
    protected JwtDecoder jwtDecoder;

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry r) {
        r.add("spring.data.redis.host", Containers.REDIS::getHost);
        r.add("spring.data.redis.port", () -> Containers.REDIS.getMappedPort(6379));
        r.add("influxdb.url", Containers::influxUrl);
        r.add("influxdb.token", () -> Containers.INFLUX_TOKEN);
    }

    @BeforeEach
    void tokens() {
        for (String sub : List.of("ana", "svc", "bob", "cid")) {
            when(jwtDecoder.decode("tok-" + sub)).thenReturn(Jwt.withTokenValue("tok-" + sub)
                    .header("alg", "none").subject(sub).claim("typ", "Bearer")
                    .claim("realm_access", Map.of("roles", List.of("ROLE_USER")))
                    .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build());
        }
    }

    protected String url(String path) {
        return "http://localhost:" + port + path;
    }

    protected String ws(String path) {
        return "ws://localhost:" + port + path;
    }
}
