package com.eric.bff.config;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;

// Timeouts of the BFF's HTTP clients (PADRAO-BFF.md section 8)
public final class HttpClientTimeouts {

    public static final Duration CONNECT = Duration.ofSeconds(5);
    // Data Access cuts each query at 30 s
    public static final Duration QUERY_READ = Duration.ofSeconds(35);

    private HttpClientTimeouts() {
    }

    public static ClientHttpRequestFactory queryRequestFactory() {
        return requestFactory(CONNECT, QUERY_READ);
    }

    public static ClientHttpRequestFactory requestFactory(Duration connect, Duration read) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(connect).build());
        factory.setReadTimeout(read);
        return factory;
    }
}
