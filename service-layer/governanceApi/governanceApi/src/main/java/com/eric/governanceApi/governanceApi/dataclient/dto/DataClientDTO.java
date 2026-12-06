package com.eric.governanceApi.governanceApi.dataclient.dto;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

import com.eric.governanceApi.governanceApi.dataclient.domain.DataClient;

public record DataClientDTO(
        String clientId,
        String name,
        boolean enabled,
        List<GroupRef> groups,
        Instant createdAt,
        String createdByUsername,
        Instant revokedAt,
        String revokedByUsername
) {
    public static DataClientDTO from(DataClient c) {
        List<GroupRef> groups = c.getGroups().stream()
                .map(g -> new GroupRef(g.getGroup().getGroupId(), g.getGroup().getName()))
                .sorted(Comparator.comparing(GroupRef::name))
                .toList();
        return new DataClientDTO(c.getClientId(), c.getName(), c.isEnabled(), groups, c.getCreatedAt(),
                c.getCreatedByUsername(), c.getRevokedAt(), c.getRevokedByUsername());
    }
}
