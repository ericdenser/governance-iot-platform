package com.eric.governanceApi.governanceApi.command.client;

import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.Level;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;

// A WIFI_SET command carries a Wi-Fi password: sending it to the agent never logs it
@ExtendWith(OutputCaptureExtension.class)
class AgentClientLogTest {

    @Test
    void commandPayloadIsNotLogged(CapturedOutput output) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://agent/agent/broadcast"))
              .andRespond(withSuccess("{\"publishedTo\":[\"dev-1\"],\"failed\":[]}", MediaType.APPLICATION_JSON));

        OAuth2AuthorizedClientManager auth = mock(OAuth2AuthorizedClientManager.class);
        OAuth2AuthorizedClient authorized = mock(OAuth2AuthorizedClient.class);
        when(authorized.getAccessToken()).thenReturn(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
            "token", Instant.now(), Instant.now().plusSeconds(60)));
        when(auth.authorize(any())).thenReturn(authorized);

        AgentClient client = new AgentClient(builder.build(), auth);
        ReflectionTestUtils.setField(client, "agentBaseUrl", "http://agent");

        // the exchange with the agent is only written in DEBUG
        ((Logger) LoggerFactory.getLogger(AgentClient.class)).setLevel(Level.DEBUG);
        client.broadcastCommands(DeviceCommands.WIFI_SET, Map.of("ssid", "novo", "password", "abcdefgh"), List.of("dev-1"));

        assertThat(output.getOut()).contains("WIFI_SET").doesNotContain("abcdefgh");
    }
}
