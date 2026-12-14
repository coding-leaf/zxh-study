package com.zxh.domain.port;

import java.util.OptionalInt;

public interface TokenVersionCachePort {

    OptionalInt getTokenVersion(long userId);

    void putTokenVersion(long userId, int tokenVersion);

    void evictTokenVersion(long userId);
}
