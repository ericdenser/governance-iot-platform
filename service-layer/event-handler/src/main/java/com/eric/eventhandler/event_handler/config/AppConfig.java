package com.eric.eventhandler.event_handler.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

@Configuration
@EnableAsync
@EnableScheduling
public class AppConfig {

    @Bean
    public RestClient restClient() {
        return traced(RestClient.builder()).build();
    }

    // The govApi logs the event with the id of the device message
    public static RestClient.Builder traced(RestClient.Builder builder) {
        return builder.requestInterceptor((request, body, execution) -> {
            request.getHeaders().set(RequestTrace.HEADER, RequestTrace.current());
            return execution.execute(request, body);
        });
    }

    @Bean
    public ObjectMapper objectMapper() {
        return new ObjectMapper()
            .enable(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }
}
