package com.eric.governanceApi.governanceApi.command.client;

import com.eric.governanceApi.governanceApi.command.domain.DeviceCommands;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.shared.exception.InfrastructureException;
import com.eric.governanceApi.governanceApi.command.dto.AgentBroadcastResultDTO;
import lombok.extern.slf4j.Slf4j;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class AgentClient {

    private final RestClient restClient;
    private final OAuth2AuthorizedClientManager authorizedClientManager;

    @Value("${agent.url}")
    private String agentBaseUrl;

    public AgentClient(RestClient restClient, OAuth2AuthorizedClientManager authorizedClientManager) {
        this.restClient = restClient;
        this.authorizedClientManager = authorizedClientManager;
    }

    private String fetchToken() {
        OAuth2AuthorizeRequest authorizeRequest = OAuth2AuthorizeRequest
                .withClientRegistrationId("gov-api")
                .principal("gov-api")
                .build();
        OAuth2AuthorizedClient authorizedClient = authorizedClientManager.authorize(authorizeRequest);
        if (authorizedClient == null || authorizedClient.getAccessToken() == null) {
            throw new InfrastructureException(ErrorCode.AGENT_UNREACHABLE,
                "Não foi possível obter token OAuth2 para o agent-mqtt.");
        }
        return authorizedClient.getAccessToken().getTokenValue();
    }

    public AgentBroadcastResultDTO broadcastCommands(DeviceCommands command, Map<String, Object> payload, List<String> targetDevices) {
        Map<String, Object> request = Map.of(
            "command",       command,
            "payload",       payload,
            "targetDevices", targetDevices
        );

        MDC.put("cmd", command.name());
        // never the payload: WIFI_SET carries a Wi-Fi password
        log.debug("Enviando {} para os devices {}", command, targetDevices);

        try {
            AgentBroadcastResultDTO response = restClient.post()
                    .uri(agentBaseUrl + "/agent/broadcast")
                    .header("Authorization", "Bearer " + fetchToken())
                    .body(request)
                    .retrieve()
                    .body(AgentBroadcastResultDTO.class);

            log.debug("Agent respondeu: {}", response);
            return response;

        } catch (ResourceAccessException e) {
            log.error("Comando {} não enviado: agent-mqtt fora do ar: {}", command, e.getMessage());
            throw new InfrastructureException(ErrorCode.AGENT_UNREACHABLE,
                "Agent offline. Comando cancelado.");
        } catch (InfrastructureException e) {
            throw e;
        } catch (Exception e) {
            // a refusal or Keycloak out is one line; anything else is a bug and keeps its stack trace
            boolean known = e instanceof RestClientException || e instanceof OAuth2AuthorizationException;
            log.error("Comando {} não enviado: o agent-mqtt recusou ou falhou: {}", command, e.getMessage(), known ? null : e);
            throw new InfrastructureException(ErrorCode.AGENT_UNREACHABLE,
                "Falha na comunicação com o Agent: " + e.getMessage());
        }
    }
}
