package com.zxh.domain.port;

import com.zxh.domain.auth.UserRole;

import java.util.Objects;

public record TokenClaims(
        long userId,
        UserRole role,
        Long institutionId,
        int tokenVersion
) {
    public TokenClaims {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId must be positive, got: " + userId);
        }
        Objects.requireNonNull(role, "role must not be null");
        if (tokenVersion < 1) {
            throw new IllegalArgumentException("tokenVersion must be >= 1, got: " + tokenVersion);
        }
    }
}
