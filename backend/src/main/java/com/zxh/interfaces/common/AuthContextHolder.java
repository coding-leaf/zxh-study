package com.zxh.interfaces.common;

import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;

import java.util.Optional;

public final class AuthContextHolder {

    private static final ThreadLocal<AuthenticatedUser> HOLDER = new ThreadLocal<>();

    private AuthContextHolder() {
    }

    public static void set(AuthenticatedUser user) {
        if (user == null) {
            HOLDER.remove();
        } else {
            HOLDER.set(user);
        }
    }

    public static Optional<AuthenticatedUser> getOptional() {
        return Optional.ofNullable(HOLDER.get());
    }

    public static AuthenticatedUser requireCurrentUser() {
        AuthenticatedUser user = HOLDER.get();
        if (user == null) {
            throw new BizException(
                    ErrorCode.UNAUTHORIZED,
                    ErrorCode.UNAUTHORIZED.userMessage(),
                    "missing authenticated user in AuthContextHolder"
            );
        }
        return user;
    }

    public static void clear() {
        HOLDER.remove();
    }
}
