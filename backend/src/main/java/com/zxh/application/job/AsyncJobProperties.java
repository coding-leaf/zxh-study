package com.zxh.application.job;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Configuration;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "zxh.async-jobs")
public record AsyncJobProperties(
        @DefaultValue("2") @Min(1) @Max(2) int maxConcurrency,
        @DefaultValue("1000") @Min(50) long pollIntervalMs,
        @DefaultValue("10000") @Min(100) long reclaimIntervalMs,
        @DefaultValue("60") @Min(1) long defaultLeaseSeconds,
        @DefaultValue("5") @Min(1) long baseBackoffSeconds,
        @DefaultValue("300") @Min(1) long maxBackoffSeconds,
        @DefaultValue("3") @Min(1) int defaultMaxAttempts,
        @DefaultValue Scheduler scheduler
) {

    public AsyncJobProperties {
        if (maxConcurrency < 1 || maxConcurrency > 2) {
            throw new IllegalArgumentException(
                    "zxh.async-jobs.max-concurrency must be in [1, 2] for 2C2G safety, got: " + maxConcurrency
            );
        }
        if (pollIntervalMs <= 0 || reclaimIntervalMs <= 0 || defaultLeaseSeconds <= 0
                || baseBackoffSeconds <= 0 || maxBackoffSeconds <= 0 || defaultMaxAttempts <= 0) {
            throw new IllegalArgumentException("zxh.async-jobs timing and attempt properties must be positive");
        }
        if (maxBackoffSeconds < baseBackoffSeconds) {
            throw new IllegalArgumentException(
                    "zxh.async-jobs.max-backoff-seconds must be >= base-backoff-seconds"
            );
        }
        if (scheduler == null) {
            scheduler = new Scheduler(true);
        }
    }

    public static AsyncJobProperties defaults() {
        return new AsyncJobProperties(2, 1000L, 10000L, 60L, 5L, 300L, 3, new Scheduler(true));
    }

    public record Scheduler(@DefaultValue("true") boolean enabled) {
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AsyncJobProperties.class)
    static class PropertiesRegistrar {
    }
}
