package com.zxh.infrastructure.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.zxh.domain.auth.User;
import com.zxh.domain.auth.UserRole;
import com.zxh.domain.port.IssuedToken;
import com.zxh.domain.port.TokenClaims;
import com.zxh.domain.port.TokenPort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

@Component
public class NimbusJwtTokenAdapter implements TokenPort {

    private static final int MIN_HS256_SECRET_BYTES = 32;
    private static final String CLAIM_ROLE = "role";
    private static final String CLAIM_INSTITUTION_ID = "institutionId";
    private static final String CLAIM_TOKEN_VERSION = "tv";

    private final byte[] secretBytes;
    private final long ttlSeconds;

    public NimbusJwtTokenAdapter(
            @Value("${zxh.auth.jwt-secret}") String jwtSecret,
            @Value("${zxh.auth.jwt-ttl-seconds:7200}") long ttlSeconds
    ) {
        if (jwtSecret == null || jwtSecret.getBytes(StandardCharsets.UTF_8).length < MIN_HS256_SECRET_BYTES) {
            throw new IllegalStateException("zxh.auth.jwt-secret must be at least 32 UTF-8 bytes for HS256");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("zxh.auth.jwt-ttl-seconds must be positive");
        }
        this.secretBytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
        this.ttlSeconds = ttlSeconds;
    }

    @Override
    public IssuedToken issueAccessToken(User user) {
        if (user.userId() == null) {
            throw new IllegalArgumentException("Cannot issue token for user without userId");
        }
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(ttlSeconds);

        JWTClaimsSet.Builder claimsBuilder = new JWTClaimsSet.Builder()
                .subject(Long.toString(user.userId()))
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(expiresAt))
                .claim(CLAIM_ROLE, user.role().name())
                .claim(CLAIM_TOKEN_VERSION, user.tokenVersion());

        if (user.institutionId() != null) {
            claimsBuilder.claim(CLAIM_INSTITUTION_ID, user.institutionId());
        }

        SignedJWT signedJwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claimsBuilder.build());
        try {
            signedJwt.sign(new MACSigner(secretBytes));
            return new IssuedToken(signedJwt.serialize(), expiresAt);
        } catch (JOSEException ex) {
            throw new IllegalStateException("Failed to sign HS256 access token", ex);
        }
    }

    @Override
    public Optional<TokenClaims> parseAccessToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        try {
            SignedJWT signedJwt = SignedJWT.parse(rawToken);
            if (!JWSAlgorithm.HS256.equals(signedJwt.getHeader().getAlgorithm())) {
                return Optional.empty();
            }
            if (!signedJwt.verify(new MACVerifier(secretBytes))) {
                return Optional.empty();
            }

            JWTClaimsSet claims = signedJwt.getJWTClaimsSet();
            Date expirationTime = claims.getExpirationTime();
            if (expirationTime == null || !expirationTime.toInstant().isAfter(Instant.now())) {
                return Optional.empty();
            }

            String subject = claims.getSubject();
            String roleClaim = claims.getStringClaim(CLAIM_ROLE);
            Object tvObj = claims.getClaim(CLAIM_TOKEN_VERSION);
            if (subject == null || roleClaim == null || !(tvObj instanceof Number tvNumber)) {
                return Optional.empty();
            }

            long userId = Long.parseLong(subject);
            UserRole role = UserRole.valueOf(roleClaim);
            int tokenVersion = tvNumber.intValue();
            Long institutionId = extractOptionalLong(claims.getClaim(CLAIM_INSTITUTION_ID));

            return Optional.of(new TokenClaims(userId, role, institutionId, tokenVersion));
        } catch (ParseException | JOSEException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private static Long extractOptionalLong(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(raw.toString());
    }
}
