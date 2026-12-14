package com.zxh.application.auth;

import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.auth.User;
import com.zxh.domain.auth.UserRole;
import com.zxh.domain.auth.UserStatus;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.port.IssuedToken;
import com.zxh.domain.port.PasswordHasherPort;
import com.zxh.domain.port.TokenClaims;
import com.zxh.domain.port.TokenPort;
import com.zxh.domain.port.TokenVersionCachePort;
import com.zxh.domain.port.UserRepositoryPort;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Locale;
import java.util.OptionalInt;

@Service
public class AuthService {

    private final UserRepositoryPort userRepositoryPort;
    private final TokenVersionCachePort tokenVersionCachePort;
    private final TokenPort tokenPort;
    private final PasswordHasherPort passwordHasherPort;
    private final TransactionTemplate transactionTemplate;

    public AuthService(
            UserRepositoryPort userRepositoryPort,
            TokenVersionCachePort tokenVersionCachePort,
            TokenPort tokenPort,
            PasswordHasherPort passwordHasherPort,
            TransactionTemplate transactionTemplate
    ) {
        this.userRepositoryPort = userRepositoryPort;
        this.tokenVersionCachePort = tokenVersionCachePort;
        this.tokenPort = tokenPort;
        this.passwordHasherPort = passwordHasherPort;
        this.transactionTemplate = transactionTemplate;
    }

    public RegisteredUser register(RegisterCommand command) {
        String normalizedUsername = command.username().trim();
        String normalizedEmail = command.email().trim().toLowerCase(Locale.ROOT);
        String passwordHash = passwordHasherPort.hash(command.password());

        User toInsert = new User(
                null,
                normalizedUsername,
                normalizedEmail,
                passwordHash,
                UserRole.STUDENT,
                null,
                1,
                UserStatus.ACTIVE,
                null,
                null
        );

        try {
            User saved = transactionTemplate.execute(status -> userRepositoryPort.insert(toInsert));
            if (saved == null || saved.userId() == null) {
                throw new BizException(
                        ErrorCode.SYS_INTERNAL_ERROR,
                        ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                        "register insert returned null user for username=" + normalizedUsername
                );
            }
            return new RegisteredUser(saved.userId(), saved.username(), saved.email(), saved.role());
        } catch (DuplicateKeyException ex) {
            throw new BizException(
                    ErrorCode.CONFLICT,
                    "用户名或邮箱已被注册",
                    "duplicate user registration username=" + normalizedUsername,
                    ex
            );
        }
    }

    public LoginResult login(LoginCommand command) {
        String normalizedUsername = command.username().trim();
        User user = userRepositoryPort.findByUsername(normalizedUsername)
                .orElseThrow(() -> new BizException(
                        ErrorCode.UNAUTHORIZED,
                        "用户名或密码错误",
                        "login failed: unknown username=" + normalizedUsername
                ));

        if (!user.isActive()) {
            throw new BizException(
                    ErrorCode.FORBIDDEN,
                    "账号已被禁用，请联系管理员",
                    "login rejected: disabled userId=" + user.userId()
            );
        }

        if (!passwordHasherPort.matches(command.password(), user.passwordHash())) {
            throw new BizException(
                    ErrorCode.UNAUTHORIZED,
                    "用户名或密码错误",
                    "login failed: password mismatch userId=" + user.userId()
            );
        }

        tokenVersionCachePort.putTokenVersion(user.userId(), user.tokenVersion());
        IssuedToken issuedToken = tokenPort.issueAccessToken(user);
        return new LoginResult(
                issuedToken.accessToken(),
                issuedToken.expiresAt(),
                user.userId(),
                user.username(),
                user.role()
        );
    }

    public AuthenticatedUser authenticate(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new BizException(
                    ErrorCode.UNAUTHORIZED,
                    ErrorCode.UNAUTHORIZED.userMessage(),
                    "missing bearer token"
            );
        }

        TokenClaims claims = tokenPort.parseAccessToken(rawToken)
                .orElseThrow(() -> new BizException(
                        ErrorCode.UNAUTHORIZED,
                        ErrorCode.UNAUTHORIZED.userMessage(),
                        "invalid or expired access token"
                ));

        int latestTokenVersion = resolveLatestTokenVersion(claims.userId());
        if (claims.tokenVersion() != latestTokenVersion) {
            throw new BizException(
                    ErrorCode.UNAUTHORIZED,
                    ErrorCode.UNAUTHORIZED.userMessage(),
                    "token_version mismatch userId=" + claims.userId()
            );
        }

        return new AuthenticatedUser(claims.userId(), claims.role(), claims.institutionId());
    }

    public int revokeAllTokens(AuthenticatedUser currentUser) {
        Integer newVersion = transactionTemplate.execute(status ->
                userRepositoryPort.incrementTokenVersion(currentUser.userId())
                        .orElseThrow(() -> new BizException(
                                ErrorCode.UNAUTHORIZED,
                                ErrorCode.UNAUTHORIZED.userMessage(),
                                "revoke failed: user not found userId=" + currentUser.userId()
                        ))
        );
        if (newVersion == null) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "revoke transaction returned null version userId=" + currentUser.userId()
            );
        }
        // Update cache AFTER DB commit so concurrent requests cannot re-populate the stale version.
        tokenVersionCachePort.putTokenVersion(currentUser.userId(), newVersion);
        return newVersion;
    }

    private int resolveLatestTokenVersion(long userId) {
        OptionalInt cached = tokenVersionCachePort.getTokenVersion(userId);
        if (cached.isPresent()) {
            return cached.getAsInt();
        }

        User user = userRepositoryPort.findById(userId)
                .orElseThrow(() -> new BizException(
                        ErrorCode.UNAUTHORIZED,
                        ErrorCode.UNAUTHORIZED.userMessage(),
                        "authenticated user not found userId=" + userId
                ));

        if (!user.isActive()) {
            throw new BizException(
                    ErrorCode.UNAUTHORIZED,
                    ErrorCode.UNAUTHORIZED.userMessage(),
                    "authenticated user disabled userId=" + userId
            );
        }

        tokenVersionCachePort.putTokenVersion(userId, user.tokenVersion());
        return user.tokenVersion();
    }

    public record RegisterCommand(String username, String email, String password) {
    }

    public record RegisteredUser(long userId, String username, String email, UserRole role) {
    }

    public record LoginCommand(String username, String password) {
    }

    public record LoginResult(
            String accessToken,
            Instant expiresAt,
            long userId,
            String username,
            UserRole role
    ) {
    }
}
