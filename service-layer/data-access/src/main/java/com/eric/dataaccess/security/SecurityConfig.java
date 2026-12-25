package com.eric.dataaccess.security;

import jakarta.servlet.DispatcherType;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

import com.eric.dataaccess.web.QueryThrottle;
import com.eric.dataaccess.web.RateLimitFilter;

@Configuration
public class SecurityConfig {

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, JwtAuthenticationConverter converter, QueryThrottle throttle) throws Exception {
        http
            .csrf(c -> c.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a -> a
                .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                // /actuator only exists on the metrics port
                .requestMatchers("/livez", "/actuator/health/**", "/actuator/prometheus").permitAll()
                .requestMatchers("/data/v1/**").hasAnyAuthority("ROLE_ADMIN", "ROLE_USER", "ROLE_DATA_READER")
                .anyRequest().denyAll())
            .oauth2ResourceServer(o -> o.jwt(j -> j.jwtAuthenticationConverter(converter)))
            .addFilterBefore(new UserInLog(), AuthorizationFilter.class)
            .addFilterAfter(new RateLimitFilter(throttle), AuthorizationFilter.class);
        return http.build();
    }
}
