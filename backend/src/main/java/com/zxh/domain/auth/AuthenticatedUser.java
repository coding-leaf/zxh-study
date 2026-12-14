package com.zxh.domain.auth;

import java.util.Objects;

public record AuthenticatedUser(
        long userId,
        UserRole role,
        Long institutionId
) {
    public AuthenticatedUser {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId must be positive, got: " + userId);
        }
        Objects.requireNonNull(role, "role must not be null");
    }
}
