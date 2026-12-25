package com.eric.bff.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.web.client.RestClient;

@Configuration
public class RestClientConfig {

    private static final Logger log = LoggerFactory.getLogger(RestClientConfig.class);

    @Bean
    @Primary
    public RestClient restClient(OAuth2AuthorizedClientManager authorizedClientManager) {
        return RestClient.builder()
            .requestFactory(HttpClientTimeouts.queryRequestFactory())
            .requestInterceptor((request, body, execution) -> {
                request.getHeaders().set(RequestTrace.HEADER, RequestTrace.current());
                var response = execution.execute(request, body);
                log.debug("{} {} {}", request.getMethod(), request.getURI(), response.getStatusCode());
                return response;
            })
            .requestInterceptor(new TokenRelayInterceptor(authorizedClientManager))
            .build();
    }
}
