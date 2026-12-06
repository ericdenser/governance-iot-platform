package com.eric.governanceApi.governanceApi.shared.event;

// Something that decides who sees which device has changed; the access copy in Redis must be rebuilt
public record AccessChanged(String reason) {}
