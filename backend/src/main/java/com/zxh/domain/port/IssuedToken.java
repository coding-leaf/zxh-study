package com.zxh.domain.port;

import java.time.Instant;
import java.util.Objects;

public record IssuedToken(
        String accessToken,
        Instant expiresAt
) {
    public IssuedToken {
        Objects.requireNonNull(accessToken, "accessToken must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
    }
}
