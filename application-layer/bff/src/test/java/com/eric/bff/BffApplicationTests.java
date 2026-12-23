package com.eric.bff;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

// Starts the whole application: catches a bean that cannot be created. Nothing here is reached at startup
@SpringBootTest(properties = {
    "KEYCLOAK_ISSUER_URI=http://localhost:1/realms/test",
    "KEYCLOAK_ADMIN_URL=http://localhost:1/admin/realms/test",
    "BFF_CLIENT_SECRET=test",
    "FRONTEND_URL=http://localhost:1",
    "GOVAPI_URL=http://localhost:1"
})
class BffApplicationTests {

	@Test
	void contextLoads() {
	}

}
