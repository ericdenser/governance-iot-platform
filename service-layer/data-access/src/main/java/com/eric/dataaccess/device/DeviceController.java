package com.eric.dataaccess.device;

import java.util.List;
import java.util.Set;

import org.springframework.security.core.Authentication;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.eric.dataaccess.scope.AccessScope;
import com.eric.dataaccess.security.Caller;
import com.eric.dataaccess.telemetry.Ids;
import com.eric.dataaccess.telemetry.InfluxReader;
import com.eric.dataaccess.telemetry.InfluxReader.Metric;
import com.eric.dataaccess.telemetry.QueryCache;
import com.eric.dataaccess.web.DataAccessLimits;

@RestController
@RequestMapping("/data/v1")
public class DeviceController {

    private final AccessScope scope;
    private final DeviceDirectory directory;
    private final InfluxReader influx;
    private final QueryCache cache;
    private final DataAccessLimits limits;

    public record Latest(String deviceId, Map<String, Metric> metrics) {}

    public DeviceController(AccessScope scope, DeviceDirectory directory, InfluxReader influx, QueryCache cache, DataAccessLimits limits) {
        this.scope = scope;
        this.directory = directory;
        this.influx = influx;
        this.cache = cache;
        this.limits = limits;
    }

    @GetMapping("/devices")
    public List<DeviceView> list(@RequestParam(required = false) String group, Authentication auth) {
        Caller caller = Caller.from(auth);
        Set<String> ids = group == null ? scope.visibleDevices(caller) : scope.devicesOfGroup(caller, Ids.check(group, "group"));
        return directory.list(ids);
    }

    @GetMapping("/devices/{deviceId}/latest")
    public Latest latest(@PathVariable String deviceId, Authentication auth) {
        String id = Ids.check(deviceId, "deviceId");
        scope.requireDevice(Caller.from(auth), id);
        return cache.get("latest|" + id, limits.cache().latestTtl(), () -> new Latest(id, influx.latest(id)));
    }
}
