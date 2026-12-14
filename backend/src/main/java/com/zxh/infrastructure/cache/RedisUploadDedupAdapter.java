package com.zxh.infrastructure.cache;

import com.zxh.domain.port.UploadDedupLockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class RedisUploadDedupAdapter implements UploadDedupLockPort {

    private static final Logger log = LoggerFactory.getLogger(RedisUploadDedupAdapter.class);
    private static final String KEY_PREFIX = "zxh:material:upload:dedup:";

    private final StringRedisTemplate stringRedisTemplate;

    public RedisUploadDedupAdapter(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public boolean tryAcquire(String dedupKey, Duration ttl) {
        if (dedupKey == null || dedupKey.isBlank()) {
            throw new IllegalArgumentException("dedupKey must not be blank");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(KEY_PREFIX + dedupKey.trim(), "1", ttl);
        return Boolean.TRUE.equals(acquired);
    }

    @Override
    public void releaseQuietly(String dedupKey) {
        if (dedupKey == null || dedupKey.isBlank()) {
            return;
        }
        try {
            stringRedisTemplate.delete(KEY_PREFIX + dedupKey.trim());
        } catch (RuntimeException ex) {
            log.warn("Failed to release upload dedup lock quietly: key={}", dedupKey, ex);
        }
    }
}
