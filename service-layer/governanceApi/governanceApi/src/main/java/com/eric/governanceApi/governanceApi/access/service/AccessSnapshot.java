package com.eric.governanceApi.governanceApi.access.service;

import java.util.Map;
import java.util.Set;

// Who sees which device (by token sub) and the listing fields of every device
public record AccessSnapshot(Map<String, Set<String>> devicesBySub, Map<String, Map<String, String>> deviceFields) {}
