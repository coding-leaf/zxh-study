package com.zxh.infrastructure.cache;

import com.zxh.domain.port.AgentMemoryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Component
public class RedisAgentMemoryAdapter implements AgentMemoryPort {

    private static final Logger log = LoggerFactory.getLogger(RedisAgentMemoryAdapter.class);
    private static final String LOCK_KEY_PREFIX = "zxh:agent:lock:";
    private static final String MEMORY_KEY_PREFIX = "zxh:agent:mem:";

    private static final DefaultRedisScript<Long> RELEASE_LOCK_IF_OWNER_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;

    public RedisAgentMemoryAdapter(StringRedisTemplate stringRedisTemplate, ObjectMapper objectMapper) {
        this.stringRedisTemplate = Objects.requireNonNull(stringRedisTemplate, "stringRedisTemplate must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    public boolean tryAcquireSessionLock(
            long studentId,
            long enrollmentId,
            String sessionId,
            String ownerToken,
            Duration ttl
    ) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        if (ownerToken == null || ownerToken.isBlank()) {
            throw new IllegalArgumentException("ownerToken must not be blank");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        String key = lockKey(studentId, enrollmentId, sessionId);
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, ownerToken, ttl);
        return Boolean.TRUE.equals(acquired);
    }

    @Override
    public void releaseSessionLockQuietly(
            long studentId,
            long enrollmentId,
            String sessionId,
            String ownerToken
    ) {
        if (sessionId == null || sessionId.isBlank() || ownerToken == null || ownerToken.isBlank()) {
            return;
        }
        String key = lockKey(studentId, enrollmentId, sessionId);
        try {
            stringRedisTemplate.execute(RELEASE_LOCK_IF_OWNER_SCRIPT, List.of(key), ownerToken);
        } catch (RuntimeException ex) {
            log.warn("Failed to release agent session lock quietly: key={}", key, ex);
        }
    }

    @Override
    public List<ConversationTurn> loadRecentTurns(
            long studentId,
            long enrollmentId,
            String sessionId,
            int limit
    ) {
        if (limit <= 0 || sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        String key = memoryKey(studentId, enrollmentId, sessionId);
        List<String> rawEntries = stringRedisTemplate.opsForList().range(key, -limit, -1);
        if (rawEntries == null || rawEntries.isEmpty()) {
            return List.of();
        }
        List<ConversationTurn> turns = new ArrayList<>(rawEntries.size());
        for (String raw : rawEntries) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            try {
                turns.add(objectMapper.readValue(raw, ConversationTurn.class));
            } catch (RuntimeException ex) {
                log.warn("Skipping corrupted agent memory turn entry for key={}", key, ex);
            }
        }
        return List.copyOf(turns);
    }

    @Override
    public void appendTurn(
            long studentId,
            long enrollmentId,
            String sessionId,
            ConversationTurn turn,
            int maxTurns,
            Duration ttl
    ) {
        if (turn == null || maxTurns <= 0 || sessionId == null || sessionId.isBlank()) {
            return;
        }
        String key = memoryKey(studentId, enrollmentId, sessionId);
        String serialized = objectMapper.writeValueAsString(turn);
        stringRedisTemplate.opsForList().rightPush(key, serialized);
        stringRedisTemplate.opsForList().trim(key, -maxTurns, -1);
        if (ttl != null && !ttl.isZero() && !ttl.isNegative()) {
            stringRedisTemplate.expire(key, ttl);
        }
    }

    private static String lockKey(long studentId, long enrollmentId, String sessionId) {
        return LOCK_KEY_PREFIX + studentId + ":" + enrollmentId + ":" + sessionId.trim();
    }

    private static String memoryKey(long studentId, long enrollmentId, String sessionId) {
        return MEMORY_KEY_PREFIX + studentId + ":" + enrollmentId + ":" + sessionId.trim();
    }
}
