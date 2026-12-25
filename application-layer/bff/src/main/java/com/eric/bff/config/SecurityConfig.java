package com.eric.bff.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.util.matcher.RequestHeaderRequestMatcher;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.web.util.UriComponentsBuilder;

@EnableWebSecurity
@Configuration
public class SecurityConfig {

    private static final Logger logger = LoggerFactory.getLogger(SecurityConfig.class);

    @Autowired
    private AdminOnlyFilter adminOnlyFilter;

    @Value("${app.frontend-url}")
    private String frontendUrl;

    @Value("${app.session.cookie-secure:false}")
    private boolean cookieSecure;

    @Value("${app.session.cookie-same-site:Lax}")
    private String cookieSameSite;

    @Value("${app.session.cookie-path:/}")
    private String cookiePath;

    @Value("${app.session.cookie-name:SESSION}")
    private String cookieName;

    @Value("${app.keycloak-issuer-uri}")
    private String keycloakIssuerUri;

    @Bean
    public CookieSerializer cookieSerializer() {
        DefaultCookieSerializer s = new DefaultCookieSerializer();
        s.setCookieName(cookieName);
        s.setSameSite(cookieSameSite);
        s.setUseSecureCookie(cookieSecure);
        s.setCookiePath(cookiePath);
        return s;
    }

    @Bean
    public CookieCsrfTokenRepository csrfTokenRepository() {
        CookieCsrfTokenRepository repo = CookieCsrfTokenRepository.withHttpOnlyFalse();
        // Same path as the session cookie so apps on a shared domain don't overwrite each other
        repo.setCookieCustomizer(cookie -> cookie.sameSite("Strict").path(cookiePath));
        return repo;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        return http
            .headers(headers -> headers
                .contentSecurityPolicy(csp -> csp.policyDirectives(
                    "default-src 'self'; " +
                    "script-src 'self'; " +
                    "style-src 'self' https://fonts.googleapis.com 'unsafe-inline'; " +
                    "font-src 'self' https://fonts.gstatic.com; " +
                    "img-src 'self' data: https://*.basemaps.cartocdn.com; " +
                    "connect-src 'self'; " +
                    "object-src 'none'; " +
                    "base-uri 'self'; " +
                    "form-action 'self'; " +
                    "frame-ancestors 'none'"
                ))
                .referrerPolicy(ref -> ref.policy(
                    org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.SAME_ORIGIN
                ))
            )
            .csrf(csrf -> csrf
                .spa()
                .csrfTokenRepository(csrfTokenRepository())
            )
            .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class)
            .addFilterBefore(new UserInLog(), UsernamePasswordAuthenticationFilter.class)
            .addFilterAfter(adminOnlyFilter, UsernamePasswordAuthenticationFilter.class)
            // 20 req/s per user, bursts up to 40 (a screen loads several calls at once); SSE is not counted
            .addFilterAfter(new UserRateLimitFilter(20, 40, System::nanoTime), AdminOnlyFilter.class)
            .exceptionHandling(ex -> ex
                .defaultAuthenticationEntryPointFor(
                    new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                    new RequestHeaderRequestMatcher("X-Requested-With", "XMLHttpRequest")
                )
                // EventSource não envia X-Requested-With; sem sessão levaria 302
                // pro Keycloak (cross-origin) e o SSE falharia sem status
                .defaultAuthenticationEntryPointFor(
                    new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                    PathPatternRequestMatcher.withDefaults().matcher("/realtime/**")
                )
            )
            .authorizeHttpRequests(req -> req
                // /actuator only exists on the metrics port
                .requestMatchers("/livez", "/actuator/health/**", "/actuator/prometheus").permitAll()
                .requestMatchers("/", "/public/**", "/login", "/favicon.ico", "/error", "/me").permitAll()
                .anyRequest().authenticated()
            )
            .oauth2Login(auth -> auth
                .loginPage("/login")
                .defaultSuccessUrl(frontendUrl + "/home", true)
                .failureHandler((request, response, exception) -> {
                    logger.warn("Login recusado: {}", exception.getMessage());
                    if (request.getSession(false) != null) {
                        request.getSession(false).invalidate();
                    }
                    response.sendRedirect(frontendUrl + "/");
                })
            )
            .logout(log -> log
                .logoutSuccessHandler(oidcLogoutSuccessHandler())
                .invalidateHttpSession(true)
                .deleteCookies(cookieName)
            )
            .build();
    }

    // RP-initiated logout built from the public issuer (no discovery metadata available)
    private LogoutSuccessHandler oidcLogoutSuccessHandler() {
        return (request, response, authentication) -> {
            logger.info("Logout");
            String redirect = frontendUrl + "/";
            String logoutUrl = redirect;
            if (authentication != null && authentication.getPrincipal() instanceof OidcUser oidcUser) {
                logoutUrl = UriComponentsBuilder
                        .fromUriString(keycloakIssuerUri + "/protocol/openid-connect/logout")
                        .queryParam("id_token_hint", oidcUser.getIdToken().getTokenValue())
                        .queryParam("post_logout_redirect_uri", redirect)
                        .encode()
                        .toUriString();
            }

            // XHR (SPA) gets 200 JSON with logoutUrl; normal navigation gets a 302
            if ("XMLHttpRequest".equals(request.getHeader("X-Requested-With"))) {
                response.setStatus(HttpStatus.OK.value());
                response.setContentType("application/json");
                response.getWriter().write("{\"logoutUrl\":\"" + logoutUrl.replace("\"", "\\\"") + "\"}");
            } else {
                response.sendRedirect(logoutUrl);
            }
        };
    }
}
