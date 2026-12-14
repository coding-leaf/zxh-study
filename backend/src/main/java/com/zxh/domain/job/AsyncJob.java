package com.zxh.domain.job;

import java.time.Instant;

public record AsyncJob(
        Long jobId,
        JobType jobType,
        String bizKey,
        String payloadJson,
        String traceId,
        JobStatus status,
        int priority,
        int attemptCount,
        int maxAttempts,
        Instant nextRunAt,
        Instant leaseUntil,
        String lockedBy,
        String lastErrorCode,
        String lastErrorMessage,
        Instant createdAt,
        Instant updatedAt
) {
}
