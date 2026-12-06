package com.eric.dataaccess.web;

import java.time.Duration;
import java.util.Optional;

import com.eric.dataaccess.security.Caller;

// Admission policy for data queries; new policies (minimum interval, quotas, Redis counters) are new implementations
public interface QueryThrottle {

    // Empty: go ahead (release must follow). A duration: refused, retry after it
    Optional<Duration> admit(Caller caller);

    void release(Caller caller);
}
