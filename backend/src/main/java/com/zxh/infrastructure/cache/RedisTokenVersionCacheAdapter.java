package com.zxh.infrastructure.cache;

import com.zxh.domain.port.TokenVersionCachePort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.OptionalInt;

@Component
public class RedisTokenVersionCacheAdapter implements TokenVersionCachePort {

    private static final String KEY_PREFIX = "zxh:auth:tv:";

    private final StringRedisTemplate stringRedisTemplate;
    private final Duration ttl;

    public RedisTokenVersionCacheAdapter(
            StringRedisTemplate stringRedisTemplate,
            @Value("${zxh.auth.token-version-cache-ttl-seconds:1800}") long ttlSeconds
    ) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("token-version-cache-ttl-seconds must be positive");
        }
        this.stringRedisTemplate = stringRedisTemplate;
        this.ttl = Duration.ofSeconds(ttlSeconds);
    }

    @Override
    public OptionalInt getTokenVersion(long userId) {
        String key = buildKey(userId);
        String raw = stringRedisTemplate.opsForValue().get(key);
        if (raw == null || raw.isBlank()) {
            return OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ex) {
            stringRedisTemplate.delete(key);
            return OptionalInt.empty();
        }
    }

    @Override
    public void putTokenVersion(long userId, int tokenVersion) {
        stringRedisTemplate.opsForValue().set(buildKey(userId), Integer.toString(tokenVersion), ttl);
    }

    @Override
    public void evictTokenVersion(long userId) {
        stringRedisTemplate.delete(buildKey(userId));
    }

    private static String buildKey(long userId) {
        return KEY_PREFIX + userId;
    }
}
