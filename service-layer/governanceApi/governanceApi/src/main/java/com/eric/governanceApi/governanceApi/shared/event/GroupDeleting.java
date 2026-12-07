package com.eric.governanceApi.governanceApi.shared.event;

// Published before a group is deleted; a listener may refuse by throwing
public record GroupDeleting(String groupId) {}
