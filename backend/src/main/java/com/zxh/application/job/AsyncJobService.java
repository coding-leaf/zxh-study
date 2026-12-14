package com.zxh.application.job;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.job.EnqueueResult;
import com.zxh.domain.job.JobType;
import com.zxh.domain.port.AsyncJobRepositoryPort;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Service
public class AsyncJobService {

    public static final String TRACE_ID_MDC_KEY = "traceId";

    private final AsyncJobRepositoryPort asyncJobRepositoryPort;
    private final TransactionTemplate transactionTemplate;
    private final AsyncJobProperties properties;

    public AsyncJobService(
            AsyncJobRepositoryPort asyncJobRepositoryPort,
            TransactionTemplate transactionTemplate,
            AsyncJobProperties properties
    ) {
        this.asyncJobRepositoryPort = asyncJobRepositoryPort;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
    }

    public EnqueueResult enqueue(JobType jobType, String bizKey, String payloadJson) {
        return enqueue(jobType, bizKey, payloadJson, 0, properties.defaultMaxAttempts(), Instant.now());
    }

    public EnqueueResult enqueue(
            JobType jobType,
            String bizKey,
            String payloadJson,
            int priority,
            int maxAttempts,
            Instant nextRunAt
    ) {
        Objects.requireNonNull(jobType, "jobType must not be null");
        if (bizKey == null || bizKey.isBlank()) {
            throw new IllegalArgumentException("bizKey must not be blank");
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }

        String normalizedBizKey = bizKey.trim();
        String effectivePayload = (payloadJson == null || payloadJson.isBlank()) ? "{}" : payloadJson;
        Instant effectiveNextRunAt = nextRunAt != null ? nextRunAt : Instant.now();
        String traceId = resolveCurrentTraceId();

        EnqueueResult result = transactionTemplate.execute(status ->
                asyncJobRepositoryPort.enqueueIdempotent(
                        jobType,
                        normalizedBizKey,
                        effectivePayload,
                        traceId,
                        priority,
                        maxAttempts,
                        effectiveNextRunAt
                )
        );
        if (result == null) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "enqueueIdempotent returned null for jobType=" + jobType + ", bizKey=" + normalizedBizKey
            );
        }
        return result;
    }

    static String resolveCurrentTraceId() {
        String current = MDC.get(TRACE_ID_MDC_KEY);
        if (current != null) {
            String trimmed = current.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        return UUID.randomUUID().toString().replace("-", "");
    }
}
