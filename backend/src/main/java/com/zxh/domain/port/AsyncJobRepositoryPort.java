package com.zxh.domain.port;

import com.zxh.domain.job.AsyncJob;
import com.zxh.domain.job.EnqueueResult;
import com.zxh.domain.job.JobType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AsyncJobRepositoryPort {

    EnqueueResult enqueueIdempotent(
            JobType jobType,
            String bizKey,
            String payloadJson,
            String traceId,
            int priority,
            int maxAttempts,
            Instant nextRunAt
    );

    Optional<AsyncJob> claimNextPendingJob(String workerId, Duration leaseDuration);

    boolean extendLease(long jobId, String workerId, int expectedAttemptCount, Duration leaseDuration);

    boolean markSucceeded(long jobId, String workerId, int expectedAttemptCount);

    boolean markRetryPending(
            long jobId,
            String workerId,
            int expectedAttemptCount,
            Instant nextRunAt,
            String errorCode,
            String errorMessage
    );

    boolean markFailed(
            long jobId,
            String workerId,
            int expectedAttemptCount,
            String errorCode,
            String errorMessage
    );

    boolean markDeadLetter(
            long jobId,
            String workerId,
            int expectedAttemptCount,
            String errorCode,
            String errorMessage
    );

    List<AsyncJob> reclaimExpiredLeases(Duration baseBackoff, Duration maxBackoff, String errorCode, String errorMessage);

    Optional<AsyncJob> findById(long jobId);
}
