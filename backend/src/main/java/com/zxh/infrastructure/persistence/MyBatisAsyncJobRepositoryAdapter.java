package com.zxh.infrastructure.persistence;

import com.zxh.domain.job.AsyncJob;
import com.zxh.domain.job.EnqueueResult;
import com.zxh.domain.job.JobStatus;
import com.zxh.domain.job.JobType;
import com.zxh.domain.port.AsyncJobRepositoryPort;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
public class MyBatisAsyncJobRepositoryAdapter implements AsyncJobRepositoryPort {

    private final AsyncJobMapper asyncJobMapper;

    public MyBatisAsyncJobRepositoryAdapter(AsyncJobMapper asyncJobMapper) {
        this.asyncJobMapper = asyncJobMapper;
    }

    @Override
    public EnqueueResult enqueueIdempotent(
            JobType jobType,
            String bizKey,
            String payloadJson,
            String traceId,
            int priority,
            int maxAttempts,
            Instant nextRunAt
    ) {
        Objects.requireNonNull(jobType, "jobType must not be null");
        if (bizKey == null || bizKey.isBlank()) {
            throw new IllegalArgumentException("bizKey must not be blank");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }

        String normalizedPayload = (payloadJson == null || payloadJson.isBlank()) ? "{}" : payloadJson;
        Instant effectiveNextRunAt = nextRunAt != null ? nextRunAt : Instant.now();

        AsyncJobRecord inserted = asyncJobMapper.insertIfAbsent(
                jobType.name(),
                bizKey,
                normalizedPayload,
                traceId,
                priority,
                maxAttempts,
                effectiveNextRunAt
        );
        if (inserted != null) {
            return new EnqueueResult(toDomain(inserted), true);
        }

        AsyncJobRecord existing = asyncJobMapper.findActiveByJobTypeAndBizKey(jobType.name(), bizKey);
        if (existing != null) {
            return new EnqueueResult(toDomain(existing), false);
        }

        // Handle rare race where the conflicting active job finished before the follow-up select.
        AsyncJobRecord retriedInsert = asyncJobMapper.insertIfAbsent(
                jobType.name(),
                bizKey,
                normalizedPayload,
                traceId,
                priority,
                maxAttempts,
                effectiveNextRunAt
        );
        if (retriedInsert != null) {
            return new EnqueueResult(toDomain(retriedInsert), true);
        }

        AsyncJobRecord retriedExisting = asyncJobMapper.findActiveByJobTypeAndBizKey(jobType.name(), bizKey);
        if (retriedExisting != null) {
            return new EnqueueResult(toDomain(retriedExisting), false);
        }

        throw new IllegalStateException("Unable to enqueue or locate active async job for " + jobType + ":" + bizKey);
    }

    @Override
    public Optional<AsyncJob> claimNextPendingJob(String workerId, Duration leaseDuration) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration must be positive");
        }
        double leaseSeconds = leaseDuration.toNanos() / 1_000_000_000.0d;
        AsyncJobRecord claimed = asyncJobMapper.claimNextPendingJob(workerId, leaseSeconds);
        return claimed == null ? Optional.empty() : Optional.of(toDomain(claimed));
    }

    @Override
    public boolean extendLease(long jobId, String workerId, int expectedAttemptCount, Duration leaseDuration) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration must be positive");
        }
        double leaseSeconds = leaseDuration.toNanos() / 1_000_000_000.0d;
        return asyncJobMapper.extendLease(jobId, workerId, expectedAttemptCount, leaseSeconds) > 0;
    }

    @Override
    public boolean markSucceeded(long jobId, String workerId, int expectedAttemptCount) {
        return asyncJobMapper.markSucceeded(jobId, workerId, expectedAttemptCount) > 0;
    }

    @Override
    public boolean markRetryPending(
            long jobId,
            String workerId,
            int expectedAttemptCount,
            Instant nextRunAt,
            String errorCode,
            String errorMessage
    ) {
        Instant effectiveNextRunAt = nextRunAt != null ? nextRunAt : Instant.now();
        return asyncJobMapper.markRetryPending(
                jobId,
                workerId,
                expectedAttemptCount,
                effectiveNextRunAt,
                errorCode,
                errorMessage
        ) > 0;
    }

    @Override
    public boolean markFailed(
            long jobId,
            String workerId,
            int expectedAttemptCount,
            String errorCode,
            String errorMessage
    ) {
        return asyncJobMapper.markFailed(jobId, workerId, expectedAttemptCount, errorCode, errorMessage) > 0;
    }

    @Override
    public boolean markDeadLetter(
            long jobId,
            String workerId,
            int expectedAttemptCount,
            String errorCode,
            String errorMessage
    ) {
        return asyncJobMapper.markDeadLetter(jobId, workerId, expectedAttemptCount, errorCode, errorMessage) > 0;
    }

    @Override
    public List<AsyncJob> reclaimExpiredLeases(
            Duration baseBackoff,
            Duration maxBackoff,
            String errorCode,
            String errorMessage
    ) {
        if (baseBackoff == null || baseBackoff.isNegative()) {
            throw new IllegalArgumentException("baseBackoff must be non-negative");
        }
        if (maxBackoff == null || maxBackoff.isNegative()) {
            throw new IllegalArgumentException("maxBackoff must be non-negative");
        }
        double baseBackoffSeconds = baseBackoff.toNanos() / 1_000_000_000.0d;
        double maxBackoffSeconds = Math.max(baseBackoffSeconds, maxBackoff.toNanos() / 1_000_000_000.0d);
        List<AsyncJobRecord> reclaimed = asyncJobMapper.reclaimExpiredLeases(
                baseBackoffSeconds,
                maxBackoffSeconds,
                errorCode,
                errorMessage
        );
        if (reclaimed == null || reclaimed.isEmpty()) {
            return List.of();
        }
        return reclaimed.stream().map(MyBatisAsyncJobRepositoryAdapter::toDomain).toList();
    }

    @Override
    public Optional<AsyncJob> findById(long jobId) {
        AsyncJobRecord record = asyncJobMapper.findById(jobId);
        return record == null ? Optional.empty() : Optional.of(toDomain(record));
    }

    private static AsyncJob toDomain(AsyncJobRecord record) {
        return new AsyncJob(
                record.getJobId(),
                JobType.valueOf(record.getJobType()),
                record.getBizKey(),
                record.getPayloadJson(),
                record.getTraceId(),
                JobStatus.valueOf(record.getStatus()),
                record.getPriority(),
                record.getAttemptCount(),
                record.getMaxAttempts(),
                record.getNextRunAt(),
                record.getLeaseUntil(),
                record.getLockedBy(),
                record.getLastErrorCode(),
                record.getLastErrorMessage(),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }
}
