package com.zxh.application.job;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.job.AsyncJob;
import com.zxh.domain.job.JobStatus;
import com.zxh.domain.job.JobType;
import com.zxh.domain.port.AsyncJobRepositoryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.annotation.Fallback;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class AsyncJobWorker {

    public static final String TRACE_ID_MDC_KEY = AsyncJobService.TRACE_ID_MDC_KEY;
    private static final int MAX_ERROR_MESSAGE_LENGTH = 2000;
    private static final Logger log = LoggerFactory.getLogger(AsyncJobWorker.class);

    private final AsyncJobRepositoryPort asyncJobRepositoryPort;
    private final TransactionTemplate transactionTemplate;
    private final AsyncJobProperties properties;
    private final Map<JobType, AsyncJobHandler> handlersByType;
    private final String defaultWorkerId;

    public AsyncJobWorker(
            AsyncJobRepositoryPort asyncJobRepositoryPort,
            TransactionTemplate transactionTemplate,
            AsyncJobProperties properties,
            List<AsyncJobHandler> handlers
    ) {
        this.asyncJobRepositoryPort = asyncJobRepositoryPort;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.handlersByType = indexHandlers(handlers);
        this.defaultWorkerId = "worker-" + ProcessHandle.current().pid() + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    public boolean pollAndProcessOnce() {
        return pollAndProcessOnce(defaultWorkerId);
    }

    public boolean pollAndProcessOnce(String workerId) {
        String effectiveWorkerId = requireWorkerId(workerId);
        Duration leaseDuration = Duration.ofSeconds(properties.defaultLeaseSeconds());

        // Short TX #1: claim a single job and release DB connection immediately before executing handler.
        Optional<AsyncJob> claimed = transactionTemplate.execute(status ->
                asyncJobRepositoryPort.claimNextPendingJob(effectiveWorkerId, leaseDuration)
        );
        if (claimed == null || claimed.isEmpty()) {
            return false;
        }

        executeClaimedJob(claimed.get(), effectiveWorkerId);
        return true;
    }

    public void executeClaimedJob(AsyncJob job, String workerId) {
        Objects.requireNonNull(job, "job must not be null");
        String effectiveWorkerId = requireWorkerId(workerId);
        String traceId = (job.traceId() != null && !job.traceId().isBlank())
                ? job.traceId().trim()
                : UUID.randomUUID().toString().replace("-", "");

        MDC.put(TRACE_ID_MDC_KEY, traceId);
        try {
            AsyncJobHandler handler = handlersByType.get(job.jobType());
            if (handler == null) {
                String reason = "No AsyncJobHandler registered for jobType=" + job.jobType();
                log.error("Async job failed permanently (missing handler): jobId={}, jobType={}",
                        job.jobId(), job.jobType());
                boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(status ->
                        asyncJobRepositoryPort.markFailed(
                                job.jobId(),
                                effectiveWorkerId,
                                job.attemptCount(),
                                ErrorCode.SYS_INTERNAL_ERROR.code(),
                                truncateErrorMessage(reason)
                        )
                ));
                if (!updated) {
                    logFencingRejected(job, effectiveWorkerId, "FAILED");
                }
                return;
            }

            try {
                // Execute outside any DB transaction so external IO / AI calls never hold Hikari connections.
                handler.handle(job);

                // Short TX #2: CAS write-back guarded by job_id + RUNNING + locked_by + attempt_count.
                boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(status ->
                        asyncJobRepositoryPort.markSucceeded(job.jobId(), effectiveWorkerId, job.attemptCount())
                ));
                if (!updated) {
                    logFencingRejected(job, effectiveWorkerId, "SUCCEEDED");
                }
            } catch (BizException ex) {
                ErrorCode errorCode = ex.errorCode();
                String detail = resolveBizErrorDetail(ex);
                if (!errorCode.retryable()) {
                    log.warn("Async job failed permanently (non-retryable): jobId={}, jobType={}, errorCode={}, detail={}",
                            job.jobId(), job.jobType(), errorCode.code(), detail);
                    boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(status ->
                            asyncJobRepositoryPort.markFailed(
                                    job.jobId(),
                                    effectiveWorkerId,
                                    job.attemptCount(),
                                    errorCode.code(),
                                    detail
                            )
                    ));
                    if (!updated) {
                        logFencingRejected(job, effectiveWorkerId, "FAILED");
                    }
                } else {
                    handleRetryableFailure(job, effectiveWorkerId, errorCode.code(), detail, ex);
                }
            } catch (RuntimeException ex) {
                String detail = resolveUnexpectedErrorDetail(ex);
                handleRetryableFailure(job, effectiveWorkerId, ErrorCode.SYS_INTERNAL_ERROR.code(), detail, ex);
            }
        } finally {
            MDC.clear();
        }
    }

    public int reclaimExpiredLeases() {
        Duration baseBackoff = Duration.ofSeconds(properties.baseBackoffSeconds());
        Duration maxBackoff = Duration.ofSeconds(properties.maxBackoffSeconds());
        List<AsyncJob> reclaimed = transactionTemplate.execute(status ->
                asyncJobRepositoryPort.reclaimExpiredLeases(
                        baseBackoff,
                        maxBackoff,
                        ErrorCode.JOB_LEASE_EXPIRED.code(),
                        ErrorCode.JOB_LEASE_EXPIRED.userMessage()
                )
        );
        if (reclaimed == null || reclaimed.isEmpty()) {
            return 0;
        }
        log.warn("Reclaimed {} expired async job lease(s)", reclaimed.size());
        for (AsyncJob reclaimedJob : reclaimed) {
            if (reclaimedJob.status() == JobStatus.DEAD_LETTER) {
                String errorCode = reclaimedJob.lastErrorCode() != null
                        ? reclaimedJob.lastErrorCode()
                        : ErrorCode.JOB_LEASE_EXPIRED.code();
                String errorMessage = reclaimedJob.lastErrorMessage() != null
                        ? reclaimedJob.lastErrorMessage()
                        : ErrorCode.JOB_LEASE_EXPIRED.userMessage();
                invokeOnDeadLetterSafely(reclaimedJob, errorCode, errorMessage);
            }
        }
        return reclaimed.size();
    }

    private void handleRetryableFailure(
            AsyncJob job,
            String workerId,
            String errorCode,
            String errorMessage,
            Throwable cause
    ) {
        if (job.attemptCount() < job.maxAttempts()) {
            Duration backoff = computeBackoff(job.attemptCount());
            Instant nextRunAt = Instant.now().plus(backoff);
            log.warn("Async job failed with retryable error, scheduling retry: jobId={}, jobType={}, attempt={}/{}, backoffSeconds={}, errorCode={}, detail={}",
                    job.jobId(), job.jobType(), job.attemptCount(), job.maxAttempts(),
                    backoff.toSeconds(), errorCode, errorMessage, cause);
            boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(status ->
                    asyncJobRepositoryPort.markRetryPending(
                            job.jobId(),
                            workerId,
                            job.attemptCount(),
                            nextRunAt,
                            errorCode,
                            errorMessage
                    )
            ));
            if (!updated) {
                logFencingRejected(job, workerId, "PENDING(retry)");
            }
            return;
        }

        log.error("Async job exhausted maxAttempts, moving to DEAD_LETTER: jobId={}, jobType={}, attempts={}/{}, errorCode={}, detail={}",
                job.jobId(), job.jobType(), job.attemptCount(), job.maxAttempts(),
                errorCode, errorMessage, cause);
        boolean updated = Boolean.TRUE.equals(transactionTemplate.execute(status ->
                asyncJobRepositoryPort.markDeadLetter(
                        job.jobId(),
                        workerId,
                        job.attemptCount(),
                        errorCode,
                        errorMessage
                )
        ));
        if (!updated) {
            logFencingRejected(job, workerId, "DEAD_LETTER");
            return;
        }
        AsyncJob deadLetterSnapshot = new AsyncJob(
                job.jobId(),
                job.jobType(),
                job.bizKey(),
                job.payloadJson(),
                job.traceId(),
                JobStatus.DEAD_LETTER,
                job.priority(),
                job.attemptCount(),
                job.maxAttempts(),
                job.nextRunAt(),
                null,
                null,
                errorCode,
                errorMessage,
                job.createdAt(),
                Instant.now()
        );
        invokeOnDeadLetterSafely(deadLetterSnapshot, errorCode, errorMessage);
    }

    private void invokeOnDeadLetterSafely(AsyncJob job, String errorCode, String errorMessage) {
        AsyncJobHandler handler = handlersByType.get(job.jobType());
        if (handler == null) {
            log.warn("Skipping onDeadLetter callback (no handler registered): jobId={}, jobType={}",
                    job.jobId(), job.jobType());
            return;
        }
        String previousTraceId = MDC.get(TRACE_ID_MDC_KEY);
        String callbackTraceId = (job.traceId() != null && !job.traceId().isBlank())
                ? job.traceId().trim()
                : UUID.randomUUID().toString().replace("-", "");
        MDC.put(TRACE_ID_MDC_KEY, callbackTraceId);
        try {
            handler.onDeadLetter(job, errorCode, errorMessage);
        } catch (Throwable ex) {
            log.error("onDeadLetter callback failed (isolated): jobId={}, jobType={}, errorCode={}",
                    job.jobId(), job.jobType(), errorCode, ex);
        } finally {
            if (previousTraceId == null) {
                MDC.remove(TRACE_ID_MDC_KEY);
            } else {
                MDC.put(TRACE_ID_MDC_KEY, previousTraceId);
            }
        }
    }

    Duration computeBackoff(int attemptCount) {
        long baseSeconds = properties.baseBackoffSeconds();
        long maxSeconds = properties.maxBackoffSeconds();
        int shift = Math.max(0, Math.min(attemptCount - 1, 30));
        long multiplier = 1L << shift;
        long delaySeconds = (baseSeconds > maxSeconds / multiplier)
                ? maxSeconds
                : Math.min(maxSeconds, baseSeconds * multiplier);
        return Duration.ofSeconds(delaySeconds);
    }

    private static Map<JobType, AsyncJobHandler> indexHandlers(List<AsyncJobHandler> handlers) {
        if (handlers == null || handlers.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<JobType, AsyncJobHandler> map = new EnumMap<>(JobType.class);
        for (AsyncJobHandler handler : handlers) {
            JobType type = Objects.requireNonNull(handler.supportedType(), "handler.supportedType() must not be null");
            AsyncJobHandler existing = map.get(type);
            if (existing == null) {
                map.put(type, handler);
                continue;
            }
            boolean existingFallback = isFallbackHandler(existing);
            boolean candidateFallback = isFallbackHandler(handler);
            if (existingFallback && !candidateFallback) {
                log.info("Overriding fallback AsyncJobHandler {} with {} for jobType={}",
                        existing.getClass().getSimpleName(), handler.getClass().getSimpleName(), type);
                map.put(type, handler);
            } else if (!existingFallback && candidateFallback) {
                log.info("Keeping primary AsyncJobHandler {} over fallback {} for jobType={}",
                        existing.getClass().getSimpleName(), handler.getClass().getSimpleName(), type);
            } else {
                throw new IllegalStateException("Duplicate AsyncJobHandler registered for jobType=" + type);
            }
        }
        return Collections.unmodifiableMap(map);
    }

    private static boolean isFallbackHandler(AsyncJobHandler handler) {
        return AnnotationUtils.findAnnotation(handler.getClass(), Fallback.class) != null;
    }

    private static String requireWorkerId(String workerId) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        return workerId.trim();
    }

    private static void logFencingRejected(AsyncJob job, String workerId, String targetState) {
        log.warn("Fencing CAS rejected stale write-back to {}: jobId={}, workerId={}, attemptCount={}",
                targetState, job.jobId(), workerId, job.attemptCount());
    }

    private static String resolveBizErrorDetail(BizException ex) {
        String raw = (ex.detailMessage() != null && !ex.detailMessage().isBlank())
                ? ex.detailMessage()
                : ex.userMessage();
        return truncateErrorMessage(raw);
    }

    private static String resolveUnexpectedErrorDetail(RuntimeException ex) {
        String message = ex.getMessage();
        String raw = (message == null || message.isBlank())
                ? ex.getClass().getSimpleName()
                : ex.getClass().getSimpleName() + ": " + message;
        return truncateErrorMessage(raw);
    }

    private static String truncateErrorMessage(String message) {
        if (message == null) {
            return null;
        }
        return message.length() <= MAX_ERROR_MESSAGE_LENGTH
                ? message
                : message.substring(0, MAX_ERROR_MESSAGE_LENGTH);
    }
}
