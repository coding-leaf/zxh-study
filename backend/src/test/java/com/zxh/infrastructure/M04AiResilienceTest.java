package com.zxh.infrastructure;

import com.fasterxml.jackson.core.JsonParseException;
import com.openai.core.http.Headers;
import com.openai.errors.InternalServerException;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.RateLimitException;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.infrastructure.ai.ResilientAiPortAdapter;
import com.zxh.infrastructure.ai.SpringAiInvocation;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.exc.StreamReadException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class M04AiResilienceTest {

    record SampleAnswer(String topic, int confidence) {
    }

    @Test
    void shouldTripCircuitBreakerOnConsecutiveTimeoutsAndFastFailSubsequentCalls() {
        AtomicInteger calls = new AtomicInteger();
        SpringAiInvocation slowInvoker = new SpringAiInvocation() {
            @Override
            public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
                calls.incrementAndGet();
                try {
                    Thread.sleep(600L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return responseType.cast(new SampleAnswer("too-late", 1));
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                return List.of();
            }
        };

        try (ResilientAiPortAdapter adapter = new ResilientAiPortAdapter(
                slowInvoker,
                1024,
                4,
                Duration.ofMillis(120),
                50.0f,
                3,
                3,
                Duration.ofSeconds(30)
        )) {
            for (int i = 0; i < 3; i++) {
                assertThatThrownBy(() -> adapter.chatForObject("sys", "user", SampleAnswer.class))
                        .isInstanceOf(BizException.class)
                        .satisfies(ex -> {
                            BizException biz = (BizException) ex;
                            assertThat(biz.errorCode()).isEqualTo(ErrorCode.AI_UPSTREAM_TIMEOUT);
                            assertThat(biz.errorCode().httpStatus()).isEqualTo(504);
                            assertThat(biz.errorCode().retryable()).isTrue();
                        });
            }

            assertThat(calls.get()).isEqualTo(3);
            assertThat(adapter.circuitBreakerState()).isEqualTo(CircuitBreaker.State.OPEN);

            // 4th call must be rejected immediately by open circuit breaker without invoking upstream
            assertThatThrownBy(() -> adapter.chatForObject("sys", "user", SampleAnswer.class))
                    .isInstanceOf(BizException.class)
                    .satisfies(ex -> {
                        BizException biz = (BizException) ex;
                        assertThat(biz.errorCode()).isEqualTo(ErrorCode.AI_CIRCUIT_OPEN);
                        assertThat(biz.errorCode().httpStatus()).isEqualTo(503);
                        assertThat(biz.errorCode().retryable()).isTrue();
                    });
            assertThat(calls.get()).isEqualTo(3);
        }
    }

    @Test
    void shouldNeverTripCircuitBreakerOnLocal4xxValidationErrors() {
        AtomicInteger calls = new AtomicInteger();
        SpringAiInvocation countingInvoker = new SpringAiInvocation() {
            @Override
            public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
                calls.incrementAndGet();
                throw new BizException(ErrorCode.BAD_REQUEST, "simulated local 4xx");
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                calls.incrementAndGet();
                return List.of(vectorOf(1024, 0.5f));
            }
        };

        try (ResilientAiPortAdapter adapter = new ResilientAiPortAdapter(
                countingInvoker,
                1024,
                4,
                Duration.ofSeconds(5),
                50.0f,
                3,
                3,
                Duration.ofSeconds(30)
        )) {
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> adapter.chatForObject("sys", "   ", SampleAnswer.class))
                        .isInstanceOf(BizException.class)
                        .extracting(ex -> ((BizException) ex).errorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST);
                assertThatThrownBy(() -> adapter.chatForObject("sys", "hello", null))
                        .isInstanceOf(BizException.class)
                        .extracting(ex -> ((BizException) ex).errorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST);
                assertThatThrownBy(() -> adapter.embedBatch(List.of()))
                        .isInstanceOf(BizException.class)
                        .extracting(ex -> ((BizException) ex).errorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST);
                assertThatThrownBy(() -> adapter.embedBatch(List.of("valid", "  ")))
                        .isInstanceOf(BizException.class)
                        .extracting(ex -> ((BizException) ex).errorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST);
                assertThatThrownBy(() -> adapter.embed(" "))
                        .isInstanceOf(BizException.class)
                        .extracting(ex -> ((BizException) ex).errorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST);
                assertThatThrownBy(() -> adapter.embed(null))
                        .isInstanceOf(BizException.class)
                        .extracting(ex -> ((BizException) ex).errorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST);
            }

            assertThat(calls.get()).isZero();
            assertThat(adapter.circuitBreakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(adapter.circuitBreakerMetrics().getNumberOfFailedCalls()).isZero();

            // Even if a local 4xx BizException is thrown inside the invoker, CB recordException predicate must ignore it
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> adapter.chatForObject("sys", "valid prompt", SampleAnswer.class))
                        .isInstanceOf(BizException.class)
                        .extracting(ex -> ((BizException) ex).errorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST);
            }
            assertThat(calls.get()).isEqualTo(5);
            assertThat(adapter.circuitBreakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(adapter.circuitBreakerMetrics().getNumberOfFailedCalls()).isZero();
        }
    }

    @Test
    void shouldFastFailWhenBulkheadIsFullWithoutTrippingCircuitBreaker() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);

        SpringAiInvocation blockingInvoker = new SpringAiInvocation() {
            @Override
            public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return responseType.cast(new SampleAnswer("ok", 100));
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                return List.of();
            }
        };

        try (ResilientAiPortAdapter adapter = new ResilientAiPortAdapter(
                blockingInvoker,
                1024,
                2,
                Duration.ofSeconds(5),
                50.0f,
                2,
                2,
                Duration.ofSeconds(30)
        ); ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<SampleAnswer> f1 = callers.submit(() -> adapter.chatForObject("sys", "p1", SampleAnswer.class));
            Future<SampleAnswer> f2 = callers.submit(() -> adapter.chatForObject("sys", "p2", SampleAnswer.class));

            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

            // Fire 4 calls while bulkhead is saturated -> all must fast-fail with AI_CIRCUIT_OPEN
            for (int i = 0; i < 4; i++) {
                assertThatThrownBy(() -> adapter.chatForObject("sys", "overflow", SampleAnswer.class))
                        .isInstanceOf(BizException.class)
                        .satisfies(ex -> {
                            BizException biz = (BizException) ex;
                            assertThat(biz.errorCode()).isEqualTo(ErrorCode.AI_CIRCUIT_OPEN);
                            assertThat(biz.errorCode().retryable()).isTrue();
                        });
            }

            // Bulkhead sits OUTSIDE CircuitBreaker, so CB must still be CLOSED with 0 recorded failures
            assertThat(adapter.circuitBreakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(adapter.circuitBreakerMetrics().getNumberOfFailedCalls()).isZero();

            release.countDown();
            assertThat(f1.get(3, TimeUnit.SECONDS)).isEqualTo(new SampleAnswer("ok", 100));
            assertThat(f2.get(3, TimeUnit.SECONDS)).isEqualTo(new SampleAnswer("ok", 100));
            assertThat(adapter.circuitBreakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(adapter.circuitBreakerMetrics().getNumberOfFailedCalls()).isZero();
        }
    }

    @Test
    void shouldTranslateRateLimit429FromOpenAiRestClientAndSpringAiRetry() {
        RateLimitException openAi429 = RateLimitException.builder()
                .headers(Headers.builder().build())
                .build();
        RestClientResponseException rest429 = new RestClientResponseException(
                "Too Many Requests",
                HttpStatus.TOO_MANY_REQUESTS,
                "Too Many Requests",
                HttpHeaders.EMPTY,
                new byte[0],
                StandardCharsets.UTF_8
        );
        TransientAiException transient429 = new TransientAiException("HTTP 429 rate limit exceeded");

        for (RuntimeException fault : List.of(openAi429, rest429, transient429)) {
            try (ResilientAiPortAdapter adapter = adapterThrowing(fault)) {
                assertThatThrownBy(() -> adapter.chatForObject("sys", "prompt", SampleAnswer.class))
                        .isInstanceOf(BizException.class)
                        .satisfies(ex -> {
                            BizException biz = (BizException) ex;
                            assertThat(biz.errorCode()).isEqualTo(ErrorCode.AI_UPSTREAM_RATE_LIMITED);
                            assertThat(biz.errorCode().httpStatus()).isEqualTo(429);
                            assertThat(biz.errorCode().retryable()).isTrue();
                        });
                assertThat(adapter.circuitBreakerMetrics().getNumberOfFailedCalls()).isEqualTo(1);
            }
        }
    }

    @Test
    void shouldTranslateServer5xxNetworkIoAndInvalidJsonToUpstreamError() {
        InternalServerException openAi500 = InternalServerException.builder()
                .statusCode(500)
                .headers(Headers.builder().build())
                .build();
        RestClientResponseException rest502 = new RestClientResponseException(
                "Bad Gateway",
                HttpStatus.BAD_GATEWAY,
                "Bad Gateway",
                HttpHeaders.EMPTY,
                new byte[0],
                StandardCharsets.UTF_8
        );
        OpenAIIoException ioError = new OpenAIIoException("connection reset", new IOException("reset"));
        OpenAIInvalidDataException invalidData = new OpenAIInvalidDataException("malformed payload");
        RuntimeException jackson2DirtyJson = new RuntimeException(
                "Could not parse",
                new JsonParseException(null, "unexpected token")
        );
        RuntimeException jackson3DirtyJson = new RuntimeException(
                "Could not parse",
                new StreamReadException(null, "unexpected char")
        );

        for (RuntimeException fault : List.of(
                openAi500, rest502, ioError, invalidData, jackson2DirtyJson, jackson3DirtyJson
        )) {
            try (ResilientAiPortAdapter adapter = adapterThrowing(fault)) {
                assertThatThrownBy(() -> adapter.chatForObject("sys", "prompt", SampleAnswer.class))
                        .isInstanceOf(BizException.class)
                        .satisfies(ex -> {
                            BizException biz = (BizException) ex;
                            assertThat(biz.errorCode()).isEqualTo(ErrorCode.AI_UPSTREAM_ERROR);
                            assertThat(biz.errorCode().httpStatus()).isEqualTo(502);
                            assertThat(biz.errorCode().retryable()).isTrue();
                        });
                assertThat(adapter.circuitBreakerMetrics().getNumberOfFailedCalls()).isEqualTo(1);
            }
        }

        // SocketTimeoutException wrapped inside OpenAIIoException must map to AI_UPSTREAM_TIMEOUT
        OpenAIIoException socketTimeout = new OpenAIIoException("read timed out", new SocketTimeoutException("read timeout"));
        try (ResilientAiPortAdapter adapter = adapterThrowing(socketTimeout)) {
            assertThatThrownBy(() -> adapter.chatForObject("sys", "prompt", SampleAnswer.class))
                    .isInstanceOf(BizException.class)
                    .extracting(ex -> ((BizException) ex).errorCode())
                    .isEqualTo(ErrorCode.AI_UPSTREAM_TIMEOUT);
            assertThat(adapter.circuitBreakerMetrics().getNumberOfFailedCalls()).isEqualTo(1);
        }
    }

    @Test
    void shouldEnforceOutputHardValidationForNullObjectWrongCountAndWrongEmbeddingDimension() {
        SpringAiInvocation brokenOutputInvoker = new SpringAiInvocation() {
            @Override
            public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
                return null;
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                if (texts.size() == 2 && "wrong-count".equals(texts.getFirst())) {
                    return List.of(vectorOf(1024, 0.1f));
                }
                return List.of(vectorOf(512, 0.2f));
            }
        };

        try (ResilientAiPortAdapter adapter = new ResilientAiPortAdapter(
                brokenOutputInvoker,
                1024,
                4,
                Duration.ofSeconds(5),
                50.0f,
                10,
                10,
                Duration.ofSeconds(30)
        )) {
            assertThatThrownBy(() -> adapter.chatForObject("sys", "hi", SampleAnswer.class))
                    .isInstanceOf(BizException.class)
                    .extracting(ex -> ((BizException) ex).errorCode())
                    .isEqualTo(ErrorCode.AI_UPSTREAM_ERROR);

            assertThatThrownBy(() -> adapter.embedBatch(List.of("wrong-count", "second")))
                    .isInstanceOf(BizException.class)
                    .extracting(ex -> ((BizException) ex).errorCode())
                    .isEqualTo(ErrorCode.AI_UPSTREAM_ERROR);

            assertThatThrownBy(() -> adapter.embed("wrong-dim"))
                    .isInstanceOf(BizException.class)
                    .extracting(ex -> ((BizException) ex).errorCode())
                    .isEqualTo(ErrorCode.AI_UPSTREAM_ERROR);

            // All 3 upstream output contract violations count toward CircuitBreaker
            assertThat(adapter.circuitBreakerMetrics().getNumberOfFailedCalls()).isEqualTo(3);
        }
    }

    @Test
    void shouldReturnValidStructuredChatAnd1024DimEmbeddingsAndPropagateMdcTraceId() {
        AtomicReference<String> capturedTraceId = new AtomicReference<>();
        SpringAiInvocation happyInvoker = new SpringAiInvocation() {
            @Override
            public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
                capturedTraceId.set(MDC.get("traceId"));
                return responseType.cast(new SampleAnswer("Spring AI", 98));
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                return texts.stream()
                        .map(t -> vectorOf(1024, t.length() * 0.01f))
                        .toList();
            }
        };

        try (ResilientAiPortAdapter adapter = new ResilientAiPortAdapter(
                happyInvoker,
                1024,
                4,
                Duration.ofSeconds(5),
                50.0f,
                5,
                10,
                Duration.ofSeconds(30)
        )) {
            MDC.put("traceId", "m04-mdc-propagation-trace");
            try {
                SampleAnswer answer = adapter.chatForObject("You are a tutor", "Explain RAG", SampleAnswer.class);
                assertThat(answer).isEqualTo(new SampleAnswer("Spring AI", 98));
                assertThat(capturedTraceId.get()).isEqualTo("m04-mdc-propagation-trace");
            } finally {
                MDC.clear();
            }

            List<float[]> batch = adapter.embedBatch(List.of("first chunk", "second chunk"));
            assertThat(batch).hasSize(2);
            assertThat(batch.get(0)).hasSize(1024);
            assertThat(batch.get(1)).hasSize(1024);

            float[] single = adapter.embed("single chunk");
            assertThat(single).hasSize(1024);
        }
    }

    private static ResilientAiPortAdapter adapterThrowing(RuntimeException fault) {
        SpringAiInvocation failingInvoker = new SpringAiInvocation() {
            @Override
            public <T> T chatForObject(String systemPrompt, String userPrompt, Class<T> responseType) {
                throw fault;
            }

            @Override
            public List<float[]> embedBatch(List<String> texts) {
                throw fault;
            }
        };
        return new ResilientAiPortAdapter(
                failingInvoker,
                1024,
                4,
                Duration.ofSeconds(5),
                50.0f,
                5,
                10,
                Duration.ofSeconds(30)
        );
    }

    private static float[] vectorOf(int dimension, float fillValue) {
        float[] vector = new float[dimension];
        for (int i = 0; i < dimension; i++) {
            vector[i] = fillValue;
        }
        return vector;
    }
}
