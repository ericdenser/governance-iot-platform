package com.eric.governanceApi.governanceApi;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

import com.eric.governanceApi.governanceApi.support.TestPostgres;

// Starts the whole application: catches a bean that cannot be created or a schema that does not match
@SpringBootTest(properties = {
    "KEYCLOAK_ISSUER_URI=http://localhost:1/realms/test",
    "KEYCLOAK_ADMIN_URL=http://localhost:1/admin/realms/test",
    "GOVAPI_CLIENT_SECRET=test",
    "AGENT_MQTT_URL=http://localhost:1",
    "EVENT_HANDLER_URL=http://localhost:1",
    "GOVAPI_URL=http://localhost:1",
    "MINIO_ENDPOINT=http://localhost:1",
    "MINIO_PUBLIC_ENDPOINT=http://localhost:1",
    "MINIO_ACCESS_KEY=test",
    "MINIO_SECRET_KEY=test",
    "MINIO_BUCKET=test",
    "MINIO_REGION=us-east-1",
    "NVS_SCRIPT_PATH=",
    "POSTGRES_USER=unused",
    "POSTGRES_PASSWORD=unused"
})
class GovernanceApiApplicationTests {

    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestPostgres.register(registry);
        registry.add("REDIS_STREAMS_HOST", REDIS::getHost);
        registry.add("REDIS_STREAMS_PORT", () -> REDIS.getMappedPort(6379));
    }

    @Test
    void contextLoads() {
    }
}
