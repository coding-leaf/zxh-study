package com.zxh.domain.auth;

import java.time.Instant;
import java.util.Objects;

public record User(
        Long userId,
        String username,
        String email,
        String passwordHash,
        UserRole role,
        Long institutionId,
        int tokenVersion,
        UserStatus status,
        Instant createdAt,
        Instant updatedAt
) {
    public User {
        Objects.requireNonNull(username, "username must not be null");
        Objects.requireNonNull(email, "email must not be null");
        Objects.requireNonNull(passwordHash, "passwordHash must not be null");
        Objects.requireNonNull(role, "role must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (tokenVersion < 1) {
            throw new IllegalArgumentException("tokenVersion must be >= 1, got: " + tokenVersion);
        }
    }

    public boolean isActive() {
        return status == UserStatus.ACTIVE;
    }
}
