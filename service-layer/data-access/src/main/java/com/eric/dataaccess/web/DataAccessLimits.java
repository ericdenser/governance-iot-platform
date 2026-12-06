package com.eric.dataaccess.web;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

// Every limit of the service, from data-access.* (defaults in application.yaml)
@ConfigurationProperties("data-access")
public record DataAccessLimits(
        int maxPeriodDays,
        int maxPoints,
        int rawPageSize,
        int latestLookbackDays,
        int maxQueriesPerSecond,
        int maxConcurrentPerSub,
        int maxDevicesPerQuery,
        Duration onlineWindow,
        int influxMaxConcurrent,
        Duration influxCallTimeout,
        Cache cache) {

    public record Cache(int maxPoints, Duration recentTtl, Duration closedTtl, Duration latestTtl) {}
}
