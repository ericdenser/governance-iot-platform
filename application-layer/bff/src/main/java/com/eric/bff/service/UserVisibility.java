package com.eric.bff.service;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

// Which Keycloak users a non-admin may see: the members of the groups they belong to (asked to the govApi with their token)
@Service
public class UserVisibility {

    private static final ParameterizedTypeReference<List<Map<String, Object>>> ROWS = new ParameterizedTypeReference<>() {};

    private final RestClient restClient;
    private final String govApiUrl;

    public UserVisibility(RestClient restClient, @Value("${app.gov-api-url}") String govApiUrl) {
        this.restClient = restClient;
        this.govApiUrl = govApiUrl;
    }

    public Set<String> idsSharingAGroup() {
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> group : rows(govApiUrl + "/groups")) {
            List<Map<String, Object>> members;
            try {
                members = rows(govApiUrl + "/groups/" + group.get("groupId") + "/users");
            } catch (HttpClientErrorException e) {
                // a group that vanished or was left between the two calls only hides its members
                continue;
            }
            for (Map<String, Object> member : members) {
                Object id = member.get("keycloakUserId");
                if (id != null) ids.add(id.toString());
            }
        }
        return ids;
    }

    private List<Map<String, Object>> rows(String url) {
        List<Map<String, Object>> body = restClient.get().uri(url).retrieve().body(ROWS);
        return body == null ? List.of() : body;
    }
}
