package com.eric.governanceApi.governanceApi.shared.security;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

@Component
public class RoleManager implements AuthorizationManager<RequestAuthorizationContext> {

    private static final Logger logger = LoggerFactory.getLogger(RoleManager.class);

    // The path is compared decoded, the same way the controllers are routed; the raw URI can be spelled in other ways
    private record Rule(RequestMatcher path, Map<String, List<String>> rolesByMethod) {}

    // Most specific first: no wildcard before wildcard, longer before shorter
    private static final Comparator<String> MOST_SPECIFIC = Comparator
        .<String>comparingInt(p -> p.contains("*") ? 1 : 0)
        .thenComparingInt(p -> -p.length());

    private List<Rule> rules;
    private final ObjectMapper objectMapper;

    public RoleManager(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void loadRules() {
        try {
            InputStream is = new ClassPathResource("regras-acesso.json").getInputStream();
            Map<String, Map<String, List<String>>> byPath =
                objectMapper.readValue(is, new TypeReference<Map<String, Map<String, List<String>>>>() {});
            rules = byPath.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(MOST_SPECIFIC))
                .map(e -> new Rule(PathPatternRequestMatcher.withDefaults().matcher(e.getKey()), e.getValue()))
                .toList();
            logger.info("Regras de acesso carregadas: {} rotas configuradas", rules.size());
        } catch (IOException e) {
            throw new RuntimeException("Falha crítica ao carregar regras-acesso.json", e);
        }
    }

    @Override
    public AuthorizationDecision authorize(Supplier<? extends Authentication> authSupplier,
                                           RequestAuthorizationContext context) {
        HttpServletRequest request = context.getRequest();
        String uri    = request.getRequestURI();
        String method = request.getMethod();

        Optional<Map<String, List<String>>> matched = rules.stream()
            .filter(r -> r.path().matches(request))
            .findFirst()
            .map(Rule::rolesByMethod);

        if (matched.isEmpty() || !matched.get().containsKey(method)) {
            logger.warn("Acesso negado: {} {} não está em regras-acesso.json", method, uri);
            return new AuthorizationDecision(false);
        }

        Authentication auth = authSupplier.get();
        if (auth == null || !auth.isAuthenticated()) {
            return new AuthorizationDecision(false);
        }

        List<String> required = matched.get().get(method);
        for (GrantedAuthority authority : auth.getAuthorities()) {
            if (required.contains(authority.getAuthority())) {
                logger.debug("Autorizado: {} {} — role: {}", method, uri, authority.getAuthority());
                return new AuthorizationDecision(true);
            }
        }

        logger.warn("Acesso negado: {} {} exige {}, usuário tem {}", method, uri, required,
            auth.getAuthorities().stream().map(a -> a.getAuthority()).filter(a -> a != null && a.startsWith("ROLE_")).toList());
        return new AuthorizationDecision(false);
    }
}
