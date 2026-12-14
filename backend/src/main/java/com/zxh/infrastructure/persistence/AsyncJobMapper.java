package com.zxh.infrastructure.persistence;

import org.apache.ibatis.annotations.Param;

import java.time.Instant;
import java.util.List;

public interface AsyncJobMapper {

    AsyncJobRecord insertIfAbsent(
            @Param("jobType") String jobType,
            @Param("bizKey") String bizKey,
            @Param("payloadJson") String payloadJson,
            @Param("traceId") String traceId,
            @Param("priority") int priority,
            @Param("maxAttempts") int maxAttempts,
            @Param("nextRunAt") Instant nextRunAt
    );

    AsyncJobRecord findActiveByJobTypeAndBizKey(
            @Param("jobType") String jobType,
            @Param("bizKey") String bizKey
    );

    AsyncJobRecord claimNextPendingJob(
            @Param("workerId") String workerId,
            @Param("leaseSeconds") double leaseSeconds
    );

    int extendLease(
            @Param("jobId") long jobId,
            @Param("workerId") String workerId,
            @Param("expectedAttemptCount") int expectedAttemptCount,
            @Param("leaseSeconds") double leaseSeconds
    );

    int markSucceeded(
            @Param("jobId") long jobId,
            @Param("workerId") String workerId,
            @Param("expectedAttemptCount") int expectedAttemptCount
    );

    int markRetryPending(
            @Param("jobId") long jobId,
            @Param("workerId") String workerId,
            @Param("expectedAttemptCount") int expectedAttemptCount,
            @Param("nextRunAt") Instant nextRunAt,
            @Param("errorCode") String errorCode,
            @Param("errorMessage") String errorMessage
    );

    int markFailed(
            @Param("jobId") long jobId,
            @Param("workerId") String workerId,
            @Param("expectedAttemptCount") int expectedAttemptCount,
            @Param("errorCode") String errorCode,
            @Param("errorMessage") String errorMessage
    );

    int markDeadLetter(
            @Param("jobId") long jobId,
            @Param("workerId") String workerId,
            @Param("expectedAttemptCount") int expectedAttemptCount,
            @Param("errorCode") String errorCode,
            @Param("errorMessage") String errorMessage
    );

    List<AsyncJobRecord> reclaimExpiredLeases(
            @Param("baseBackoffSeconds") double baseBackoffSeconds,
            @Param("maxBackoffSeconds") double maxBackoffSeconds,
            @Param("errorCode") String errorCode,
            @Param("errorMessage") String errorMessage
    );

    AsyncJobRecord findById(@Param("jobId") long jobId);
}
