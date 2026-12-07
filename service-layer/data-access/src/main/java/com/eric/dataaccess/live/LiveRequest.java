package com.eric.dataaccess.live;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import com.eric.dataaccess.telemetry.Ids;
import com.eric.dataaccess.web.DataAccessLimits;

// Filter of a live connection (devices and/or group), validated like the /telemetry parameters
public record LiveRequest(Set<String> devices, String group, String lastEventId) {

    public static LiveRequest of(String devices, String group, String lastEventId, DataAccessLimits limits) {
        Set<String> ids = new LinkedHashSet<>();
        if (devices != null && !devices.isBlank()) {
            Arrays.stream(devices.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(d -> ids.add(Ids.check(d, "devices")));
        }
        if (ids.size() > limits.maxDevicesPerQuery()) throw new IllegalArgumentException("No máximo " + limits.maxDevicesPerQuery() + " devices por conexão");
        String g = group == null || group.isBlank() ? null : Ids.check(group, "group");
        String last = lastEventId == null || lastEventId.isBlank() ? null : lastEventId;
        if (last != null && !StreamIds.valid(last)) throw new IllegalArgumentException("Last-Event-ID inválido");
        return new LiveRequest(ids, g, last);
    }
}
