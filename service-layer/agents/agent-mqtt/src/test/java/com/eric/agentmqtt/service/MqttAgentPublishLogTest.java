package com.eric.agentmqtt.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.eclipse.paho.client.mqttv3.MqttClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.test.util.ReflectionTestUtils;

// A WIFI_SET command carries a Wi-Fi password: what the agent publishes never goes to the log
@ExtendWith(OutputCaptureExtension.class)
class MqttAgentPublishLogTest {

    @Test
    void publishedPayloadIsNotLogged(CapturedOutput output) throws Exception {
        MqttAgent agent = new MqttAgent(mock(DeviceMessageHandler.class), mock(OAuth2AuthorizedClientManager.class));
        MqttClient client = mock(MqttClient.class);
        when(client.isConnected()).thenReturn(true);
        ReflectionTestUtils.setField(agent, "client", client);

        agent.publish("commands/dev-1", "{\"command\":\"WIFI_SET\",\"payload\":{\"ssid\":\"novo\",\"password\":\"abcdefgh\"}}", 1, false);

        assertThat(output.getOut()).contains("Comando entregue ao broker").doesNotContain("abcdefgh");
    }
}
