package com.zxh.infrastructure.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.RateLimitException;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.port.AiPort;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiter;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;

public class ResilientAiPortAdapter implements AiPort, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ResilientAiPortAdapter.class);
    private static final int MAX_CAUSE_DEPTH = 12;

    private final SpringAiInvocation invocation;
    private final int expectedEmbeddingDimension;
    private final String embeddingModelVersion;
    private final Bulkhead bulkhead;
    private final CircuitBreaker circuitBreaker;
    private final TimeLimiter timeLimiter;
    private final ExecutorService executorService;

    public ResilientAiPortAdapter(SpringAiInvocation invocation, AiProperties properties) {
        this(invocation, properties, "unknown");
    }

    public ResilientAiPortAdapter(SpringAiInvocation invocation, AiProperties properties, String embeddingModelVersion) {
        this(
                invocation,
                properties.expectedEmbeddingDimension(),
                properties.bulkheadMaxConcurrent(),
                Duration.ofSeconds(properties.timeLimiterSeconds()),
                properties.cbFailureRate(),
                properties.cbMinimumCalls(),
                properties.cbSlidingWindowSize(),
                Duration.ofSeconds(properties.cbWaitOpenSeconds()),
                embeddingModelVersion
        );
    }

    public ResilientAiPortAdapter(
            SpringAiInvocation invocation,
            int expectedEmbeddingDimension,
            int bulkheadMaxConcurrent,
            Duration timeLimiterDuration,
            float cbFailureRate,
            int cbMinimumCalls,
            int cbSlidingWindowSize,
            Duration cbWaitOpenDuration
    ) {
        this(
                invocation,
                expectedEmbeddingDimension,
                bulkheadMaxConcurrent,
                timeLimiterDuration,
                cbFailureRate,
                cbMinimumCalls,
                cbSlidingWindowSize,
                cbWaitOpenDuration,
                "unknown"
        );
    }

    public ResilientAiPortAdapter(
            SpringAiInvocation invocation,
            int expectedEmbeddingDimension,
            int bulkheadMaxConcurrent,
            Duration timeLimiterDuration,
            float cbFailureRate,
            int cbMinimumCalls,
            int cbSlidingWindowSize,
            Duration cbWaitOpenDuration,
            String embeddingModelVersion
    ) {
        this.invocation = Objects.requireNonNull(invocation, "invocation must not be null");
        if (expectedEmbeddingDimension <= 0) {
            throw new IllegalArgumentException("expectedEmbeddingDimension must be positive");
        }
        this.expectedEmbeddingDimension = expectedEmbeddingDimension;
        this.embeddingModelVersion = (embeddingModelVersion == null || embeddingModelVersion.isBlank())
                ? "unknown"
                : embeddingModelVersion.trim();
        Objects.requireNonNull(timeLimiterDuration, "timeLimiterDuration must not be null");
        Objects.requireNonNull(cbWaitOpenDuration, "cbWaitOpenDuration must not be null");

        BulkheadConfig bulkheadConfig = BulkheadConfig.custom()
                .maxConcurrentCalls(bulkheadMaxConcurrent)
                .maxWaitDuration(Duration.ZERO)
                .build();
        this.bulkhead = Bulkhead.of("ai-port-bulkhead", bulkheadConfig);

        CircuitBreakerConfig circuitBreakerConfig = CircuitBreakerConfig.custom()
                .failureRateThreshold(cbFailureRate)
                .minimumNumberOfCalls(cbMinimumCalls)
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(cbSlidingWindowSize)
                .waitDurationInOpenState(cbWaitOpenDuration)
                .permittedNumberOfCallsInHalfOpenState(2)
                .recordException(ResilientAiPortAdapter::isUpstreamFault)
                .build();
        this.circuitBreaker = CircuitBreaker.of("ai-port-circuit-breaker", circuitBreakerConfig);

        TimeLimiterConfig timeLimiterConfig = TimeLimiterConfig.custom()
                .timeoutDuration(timeLimiterDuration)
                .cancelRunningFuture(true)
                .build();
        this.timeLimiter = TimeLimiter.of("ai-port-time-limiter", timeLimiterConfig);

        this.executorService = Executors.newVirtualThreadPerTaskExecutor();
    }

    @Override
    public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
        if (userPrompt == null || userPrompt.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "userPrompt must not be blank");
        }
        if (responseType == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "responseType must not be null");
        }
        return executeWithResilience("chatForObject", () -> {
            T result = invocation.chatForObject(systemPrompt, userPrompt, responseType);
            if (result == null) {
                throw new BizException(
                        ErrorCode.AI_UPSTREAM_ERROR,
                        null,
                        "AI chatForObject returned null for responseType=" + responseType.getSimpleName(),
                        null
                );
            }
            return result;
        });
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "texts must not be empty");
        }
        List<String> normalizedTexts = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            String text = texts.get(i);
            if (text == null || text.isBlank()) {
                throw new BizException(ErrorCode.BAD_REQUEST, "texts[" + i + "] must not be blank");
            }
            normalizedTexts.add(text);
        }
        List<String> immutableTexts = List.copyOf(normalizedTexts);

        return executeWithResilience("embedBatch", () -> {
            List<float[]> vectors = invocation.embedBatch(immutableTexts);
            validateEmbeddings(vectors, immutableTexts.size());
            return vectors;
        });
    }

    @Override
    public String embeddingModelVersion() {
        return embeddingModelVersion;
    }

    @Override
    public AiChatTurnResult chatTurn(AiChatTurnRequest request) {
        if (request == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "chatTurn request must not be null");
        }
        if (request.messages() == null || request.messages().isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "messages must not be empty");
        }
        return executeWithResilience("chatTurn", () -> {
            AiChatTurnResult result = invocation.chatTurn(request);
            if (result == null
                    || ((result.content() == null || result.content().isBlank()) && !result.hasToolCalls())) {
                throw new BizException(
                        ErrorCode.AI_UPSTREAM_ERROR,
                        null,
                        "AI chatTurn returned empty response",
                        null
                );
            }
            return result;
        });
    }

    public CircuitBreaker.State circuitBreakerState() {
        return circuitBreaker.getState();
    }

    public CircuitBreaker.Metrics circuitBreakerMetrics() {
        return circuitBreaker.getMetrics();
    }

    public Bulkhead.Metrics bulkheadMetrics() {
        return bulkhead.getMetrics();
    }

    @Override
    public void close() {
        executorService.shutdownNow();
    }

    private <T> T executeWithResilience(String operation, Callable<T> task) {
        Map<String, String> callerMdc = MDC.getCopyOfContextMap();
        Callable<T> mdcAwareTask = () -> {
            if (callerMdc != null) {
                MDC.setContextMap(callerMdc);
            } else {
                MDC.clear();
            }
            try {
                return task.call();
            } finally {
                MDC.clear();
            }
        };

        // Strict nesting order: Bulkhead (outer) -> CircuitBreaker (middle) -> TimeLimiter (inner)
        Callable<T> timeLimited = TimeLimiter.decorateFutureSupplier(
                timeLimiter,
                () -> executorService.submit(mdcAwareTask)
        );
        Callable<T> circuitBroken = CircuitBreaker.decorateCallable(circuitBreaker, timeLimited);
        Callable<T> bulkheaded = Bulkhead.decorateCallable(bulkhead, circuitBroken);

        try {
            return bulkheaded.call();
        } catch (Throwable throwable) {
            throw translateException(throwable, operation);
        }
    }

    private void validateEmbeddings(List<float[]> vectors, int expectedSize) {
        if (vectors == null || vectors.size() != expectedSize) {
            int actualSize = vectors == null ? -1 : vectors.size();
            throw new BizException(
                    ErrorCode.AI_UPSTREAM_ERROR,
                    null,
                    "AI embedBatch size mismatch: expected=" + expectedSize + ", actual=" + actualSize,
                    null
            );
        }
        for (int i = 0; i < vectors.size(); i++) {
            float[] vector = vectors.get(i);
            if (vector == null || vector.length != expectedEmbeddingDimension) {
                int actualDim = vector == null ? -1 : vector.length;
                throw new BizException(
                        ErrorCode.AI_UPSTREAM_ERROR,
                        null,
                        "AI embedding dimension mismatch at index " + i
                                + ": expected=" + expectedEmbeddingDimension + ", actual=" + actualDim,
                        null
                );
            }
        }
    }

    static boolean isUpstreamFault(Throwable raw) {
        Throwable root = unwrap(raw);
        if (root == null) {
            return false;
        }
        if (root instanceof BulkheadFullException || root instanceof CallNotPermittedException) {
            return false;
        }
        if (root instanceof BizException biz) {
            return isUpstreamErrorCode(biz.errorCode());
        }
        Throwable current = root;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof BizException biz) {
                return isUpstreamErrorCode(biz.errorCode());
            }
            if (current instanceof TimeoutException
                    || current instanceof SocketTimeoutException
                    || current instanceof HttpTimeoutException
                    || current instanceof OpenAIException
                    || current instanceof RestClientException
                    || current instanceof TransientAiException
                    || current instanceof NonTransientAiException
                    || current instanceof IOException
                    || current instanceof JacksonException
                    || current instanceof JsonProcessingException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isUpstreamErrorCode(ErrorCode errorCode) {
        return errorCode == ErrorCode.AI_UPSTREAM_TIMEOUT
                || errorCode == ErrorCode.AI_UPSTREAM_RATE_LIMITED
                || errorCode == ErrorCode.AI_UPSTREAM_ERROR;
    }

    private BizException translateException(Throwable raw, String operation) {
        Throwable ex = unwrap(raw);
        if (ex instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            log.warn("AI operation={} interrupted", operation);
            return new BizException(ErrorCode.AI_UPSTREAM_TIMEOUT, null, operation + " interrupted", ex);
        }
        if (ex instanceof BulkheadFullException) {
            log.warn("AI operation={} rejected by bulkhead (maxConcurrency reached)", operation);
            return new BizException(
                    ErrorCode.AI_CIRCUIT_OPEN,
                    null,
                    operation + " rejected by concurrency bulkhead",
                    ex
            );
        }
        if (ex instanceof CallNotPermittedException) {
            log.warn("AI operation={} rejected by open circuit breaker", operation);
            return new BizException(
                    ErrorCode.AI_CIRCUIT_OPEN,
                    null,
                    operation + " rejected by open circuit breaker",
                    ex
            );
        }
        if (ex instanceof BizException biz) {
            if (isUpstreamErrorCode(biz.errorCode())) {
                log.warn("AI operation={} failed with errorCode={} detail={}",
                        operation, biz.errorCode().code(), biz.detailMessage());
            }
            return biz;
        }

        // Inspect cause chain for specific upstream error classification
        Throwable current = ex;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof BizException biz) {
                return biz;
            }
            if (current instanceof TimeoutException
                    || current instanceof SocketTimeoutException
                    || current instanceof HttpTimeoutException) {
                log.warn("AI operation={} timed out via {}", operation, current.getClass().getSimpleName());
                return new BizException(
                        ErrorCode.AI_UPSTREAM_TIMEOUT,
                        null,
                        operation + " timed out (" + current.getClass().getSimpleName() + ")",
                        ex
                );
            }
            if (current instanceof RateLimitException) {
                log.warn("AI operation={} rate limited by upstream (HTTP 429)", operation);
                return new BizException(
                        ErrorCode.AI_UPSTREAM_RATE_LIMITED,
                        null,
                        operation + " rate limited by upstream (HTTP 429)",
                        ex
                );
            }
            if (current instanceof OpenAIServiceException serviceEx) {
                return translateHttpStatus(serviceEx.statusCode(), operation, serviceEx.getClass().getSimpleName(), ex);
            }
            if (current instanceof RestClientResponseException restEx) {
                return translateHttpStatus(restEx.getStatusCode().value(), operation, restEx.getClass().getSimpleName(), ex);
            }
            if (current instanceof OpenAIInvalidDataException
                    || current instanceof JacksonException
                    || current instanceof JsonProcessingException) {
                log.warn("AI operation={} failed to parse upstream payload via {}",
                        operation, current.getClass().getSimpleName());
                return new BizException(
                        ErrorCode.AI_UPSTREAM_ERROR,
                        null,
                        operation + " invalid upstream payload (" + current.getClass().getSimpleName() + ")",
                        ex
                );
            }
            if (current instanceof OpenAIIoException || current instanceof ResourceAccessException) {
                if (hasTimeoutInCauseChain(current.getCause())) {
                    log.warn("AI operation={} timed out on transport via {}",
                            operation, current.getClass().getSimpleName());
                    return new BizException(
                            ErrorCode.AI_UPSTREAM_TIMEOUT,
                            null,
                            operation + " transport timeout (" + current.getClass().getSimpleName() + ")",
                            ex
                    );
                }
                log.warn("AI operation={} network error via {}", operation, current.getClass().getSimpleName());
                return new BizException(
                        ErrorCode.AI_UPSTREAM_ERROR,
                        null,
                        operation + " upstream network error (" + current.getClass().getSimpleName() + ")",
                        ex
                );
            }
            if (current instanceof TransientAiException) {
                if (mentionsRateLimit(current.getMessage())) {
                    log.warn("AI operation={} transient rate limit via TransientAiException", operation);
                    return new BizException(
                            ErrorCode.AI_UPSTREAM_RATE_LIMITED,
                            null,
                            operation + " transient upstream rate limit",
                            ex
                    );
                }
                log.warn("AI operation={} transient error via TransientAiException", operation);
                return new BizException(
                        ErrorCode.AI_UPSTREAM_ERROR,
                        null,
                        operation + " transient upstream error",
                        ex
                );
            }
            if (current instanceof NonTransientAiException || current instanceof OpenAIException) {
                log.warn("AI operation={} upstream SDK error via {}", operation, current.getClass().getSimpleName());
                return new BizException(
                        ErrorCode.AI_UPSTREAM_ERROR,
                        null,
                        operation + " upstream SDK error (" + current.getClass().getSimpleName() + ")",
                        ex
                );
            }
            current = current.getCause();
        }

        log.warn("AI operation={} failed with unexpected {}", operation, ex.getClass().getSimpleName());
        return new BizException(
                ErrorCode.AI_UPSTREAM_ERROR,
                null,
                operation + " upstream failure (" + ex.getClass().getSimpleName() + ")",
                ex
        );
    }

    private BizException translateHttpStatus(int statusCode, String operation, String exceptionType, Throwable cause) {
        if (statusCode == 429) {
            log.warn("AI operation={} rate limited (HTTP 429) via {}", operation, exceptionType);
            return new BizException(
                    ErrorCode.AI_UPSTREAM_RATE_LIMITED,
                    null,
                    operation + " upstream HTTP 429 (" + exceptionType + ")",
                    cause
            );
        }
        if (statusCode == 408 || statusCode == 504) {
            log.warn("AI operation={} upstream timeout (HTTP {}) via {}", operation, statusCode, exceptionType);
            return new BizException(
                    ErrorCode.AI_UPSTREAM_TIMEOUT,
                    null,
                    operation + " upstream HTTP " + statusCode + " (" + exceptionType + ")",
                    cause
            );
        }
        log.warn("AI operation={} upstream error (HTTP {}) via {}", operation, statusCode, exceptionType);
        return new BizException(
                ErrorCode.AI_UPSTREAM_ERROR,
                null,
                operation + " upstream HTTP " + statusCode + " (" + exceptionType + ")",
                cause
        );
    }

    private static boolean hasTimeoutInCauseChain(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof TimeoutException
                    || current instanceof SocketTimeoutException
                    || current instanceof HttpTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean mentionsRateLimit(String message) {
        if (message == null) {
            return false;
        }
        return message.contains("429") || message.toLowerCase().contains("rate limit");
    }

    private static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        for (int depth = 0; depth < MAX_CAUSE_DEPTH
                && (current instanceof ExecutionException || current instanceof CompletionException)
                && current.getCause() != null; depth++) {
            current = current.getCause();
        }
        return current;
    }
}
