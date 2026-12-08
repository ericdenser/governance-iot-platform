package com.eric.bff.controller;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

// The device list keeps the SPA's paging, sorting and filters on the way to the govApi
class DeviceControllerTest {

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final DeviceController controller = new DeviceController(builder.build());

    @Test
    void listForwardsTheQueryAsTheBrowserEncodedIt() {
        ReflectionTestUtils.setField(controller, "govApiUrl", "http://govapi:8082");
        server.expect(requestTo("http://govapi:8082/devices?page=0&size=1000&sort=name&search=pump%20n"))
              .andExpect(method(HttpMethod.GET))
              .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/devices");
        req.setQueryString("page=0&size=1000&sort=name&search=pump%20n");
        controller.listAll(req);
        server.verify();
    }
}
