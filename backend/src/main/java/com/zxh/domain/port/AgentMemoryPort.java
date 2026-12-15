package com.zxh.domain.port;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Port for short-term Study Orchestrator Agent conversation memory and per-session concurrency lock.
 */
public interface AgentMemoryPort {

    record ConversationTurn(String userMessage, String assistantReply, Instant createdAt) {
    }

    boolean tryAcquireSessionLock(
            long studentId,
            long enrollmentId,
            String sessionId,
            String ownerToken,
            Duration ttl
    );

    void releaseSessionLockQuietly(
            long studentId,
            long enrollmentId,
            String sessionId,
            String ownerToken
    );

    List<ConversationTurn> loadRecentTurns(
            long studentId,
            long enrollmentId,
            String sessionId,
            int limit
    );

    void appendTurn(
            long studentId,
            long enrollmentId,
            String sessionId,
            ConversationTurn turn,
            int maxTurns,
            Duration ttl
    );
}
