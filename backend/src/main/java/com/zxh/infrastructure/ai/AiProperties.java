package com.zxh.infrastructure.ai;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "zxh.ai")
public record AiProperties(
        @DefaultValue("1024") @Min(1) int expectedEmbeddingDimension,
        @DefaultValue("28") @Min(1) @Max(55) long timeLimiterSeconds,
        @DefaultValue("5") @Min(1) long httpConnectSeconds,
        @DefaultValue("25") @Min(1) long httpReadSeconds,
        @DefaultValue("4") @Min(1) @Max(16) int bulkheadMaxConcurrent,
        @DefaultValue("50") @Min(1) @Max(100) float cbFailureRate,
        @DefaultValue("5") @Min(1) int cbMinimumCalls,
        @DefaultValue("10") @Min(1) int cbSlidingWindowSize,
        @DefaultValue("30") @Min(1) long cbWaitOpenSeconds
) {

    public AiProperties {
        if (expectedEmbeddingDimension <= 0) {
            throw new IllegalArgumentException("zxh.ai.expected-embedding-dimension must be positive");
        }
        if (timeLimiterSeconds <= 0 || timeLimiterSeconds >= 60) {
            throw new IllegalArgumentException(
                    "zxh.ai.time-limiter-seconds must be in (0, 60) to stay below async_jobs lease, got: " + timeLimiterSeconds
            );
        }
        if (httpConnectSeconds <= 0 || httpReadSeconds <= 0) {
            throw new IllegalArgumentException("zxh.ai HTTP timeouts must be positive");
        }
        if (bulkheadMaxConcurrent <= 0) {
            throw new IllegalArgumentException("zxh.ai.bulkhead-max-concurrent must be positive");
        }
        if (cbFailureRate <= 0 || cbFailureRate > 100) {
            throw new IllegalArgumentException("zxh.ai.cb-failure-rate must be in (0, 100]");
        }
        if (cbMinimumCalls <= 0 || cbSlidingWindowSize <= 0 || cbWaitOpenSeconds <= 0) {
            throw new IllegalArgumentException("zxh.ai circuit breaker settings must be positive");
        }
        if (cbMinimumCalls > cbSlidingWindowSize) {
            throw new IllegalArgumentException("zxh.ai.cb-minimum-calls must be <= cb-sliding-window-size");
        }
    }

    public static AiProperties defaults() {
        return new AiProperties(1024, 28L, 5L, 25L, 4, 50.0f, 5, 10, 30L);
    }
}
