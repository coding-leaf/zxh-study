package com.zxh.domain.port;

import com.zxh.domain.auth.User;

import java.util.Optional;

public interface TokenPort {

    IssuedToken issueAccessToken(User user);

    Optional<TokenClaims> parseAccessToken(String rawToken);
}
