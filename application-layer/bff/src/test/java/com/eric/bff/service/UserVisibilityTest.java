package com.eric.bff.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

// A non-admin only learns about the people who share a group with them
class UserVisibilityTest {

    private static final String GOV = "http://gov";

    @Test
    void aFarmUserOnlySeesPeopleFromTheirOwnGroups() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(GOV + "/groups"))
              .andRespond(withSuccess("[{\"groupId\":\"farm1\",\"name\":\"Fazenda 1\"}]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(GOV + "/groups/farm1/users"))
              .andRespond(withSuccess("[{\"keycloakUserId\":\"ana\",\"role\":\"VIEWER\"},{\"keycloakUserId\":\"joao\",\"role\":\"OWNER\"}]",
                      MediaType.APPLICATION_JSON));

        UserVisibility visibility = new UserVisibility(builder.build(), GOV);

        assertEquals(Set.of("ana", "joao"), visibility.idsSharingAGroup());
        server.verify();
    }

    @Test
    void someoneInNoGroupSeesNobody() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(GOV + "/groups")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        assertEquals(Set.of(), new UserVisibility(builder.build(), GOV).idsSharingAGroup());
    }

    @Test
    void aGroupThatCannotBeReadIsSkippedNotFatal() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(GOV + "/groups"))
              .andRespond(withSuccess("[{\"groupId\":\"gone\"},{\"groupId\":\"farm1\"}]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(GOV + "/groups/gone/users")).andRespond(withStatus(HttpStatus.NOT_FOUND));
        server.expect(requestTo(GOV + "/groups/farm1/users"))
              .andRespond(withSuccess("[{\"keycloakUserId\":\"ana\"}]", MediaType.APPLICATION_JSON));

        assertEquals(Set.of("ana"), new UserVisibility(builder.build(), GOV).idsSharingAGroup());
    }
}
