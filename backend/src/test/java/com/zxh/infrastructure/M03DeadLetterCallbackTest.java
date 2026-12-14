package com.zxh.infrastructure;

import com.zxh.application.job.AsyncJobHandler;
import com.zxh.application.job.AsyncJobService;
import com.zxh.application.job.AsyncJobWorker;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.job.AsyncJob;
import com.zxh.domain.job.JobStatus;
import com.zxh.domain.job.JobType;
import com.zxh.domain.port.AsyncJobRepositoryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(properties = {
        "zxh.async-jobs.scheduler.enabled=false"
})
class M03DeadLetterCallbackTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres")
    )
            .withDatabaseName("zxh_study")
            .withUsername("zxh")
            .withPassword("zxh_test_pass");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            DockerImageName.parse("redis:7-alpine")
    )
            .withCommand("redis-server", "--maxmemory", "64mb", "--appendonly", "yes")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.timeout", () -> "2s");
    }

    record DeadLetterEvent(long jobId, JobType jobType, String bizKey, String errorCode, String errorMessage, String mdcTraceId) {
    }

    static final class CallbackRecorder {
        final List<DeadLetterEvent> events = new CopyOnWriteArrayList<>();
        final AtomicReference<Consumer<AsyncJob>> handleAction = new AtomicReference<>(job -> {});
        final AtomicReference<Consumer<AsyncJob>> deadLetterHook = new AtomicReference<>(job -> {});

        void reset() {
            events.clear();
            handleAction.set(job -> {});
            deadLetterHook.set(job -> {});
        }
    }

    @TestConfiguration
    static class DeadLetterTestConfig {

        @Bean
        CallbackRecorder callbackRecorder() {
            return new CallbackRecorder();
        }

        @Bean
        AsyncJobHandler subjectiveGradeDeadLetterHandler(CallbackRecorder recorder) {
            return new AsyncJobHandler() {
                @Override
                public JobType supportedType() {
                    return JobType.SUBJECTIVE_GRADE;
                }

                @Override
                public void handle(AsyncJob job) {
                    recorder.handleAction.get().accept(job);
                }

                @Override
                public void onDeadLetter(AsyncJob job, String errorCode, String errorMessage) {
                    recorder.events.add(new DeadLetterEvent(
                            job.jobId(),
                            job.jobType(),
                            job.bizKey(),
                            errorCode,
                            errorMessage,
                            MDC.get("traceId")
                    ));
                    recorder.deadLetterHook.get().accept(job);
                }
            };
        }

        @Bean
        AsyncJobHandler resourceGenerateDeadLetterHandler(CallbackRecorder recorder) {
            return new AsyncJobHandler() {
                @Override
                public JobType supportedType() {
                    return JobType.RESOURCE_GENERATE;
                }

                @Override
                public void handle(AsyncJob job) {
                    recorder.handleAction.get().accept(job);
                }

                @Override
                public void onDeadLetter(AsyncJob job, String errorCode, String errorMessage) {
                    recorder.events.add(new DeadLetterEvent(
                            job.jobId(),
                            job.jobType(),
                            job.bizKey(),
                            errorCode,
                            errorMessage,
                            MDC.get("traceId")
                    ));
                    recorder.deadLetterHook.get().accept(job);
                }
            };
        }
    }

    private final AsyncJobService asyncJobService;
    private final AsyncJobWorker asyncJobWorker;
    private final AsyncJobRepositoryPort repositoryPort;
    private final JdbcTemplate jdbcTemplate;
    private final CallbackRecorder recorder;

    @Autowired
    M03DeadLetterCallbackTest(
            AsyncJobService asyncJobService,
            AsyncJobWorker asyncJobWorker,
            AsyncJobRepositoryPort repositoryPort,
            JdbcTemplate jdbcTemplate,
            CallbackRecorder recorder
    ) {
        this.asyncJobService = asyncJobService;
        this.asyncJobWorker = asyncJobWorker;
        this.repositoryPort = repositoryPort;
        this.jdbcTemplate = jdbcTemplate;
        this.recorder = recorder;
    }

    @BeforeEach
    void resetState() {
        jdbcTemplate.execute("TRUNCATE TABLE async_jobs RESTART IDENTITY");
        recorder.reset();
        MDC.clear();
    }

    @Test
    void shouldInvokeOnDeadLetterWhenRetryExhaustedWithTraceIdPreserved() {
        String expectedTraceId = "dlq-retry-trace-001";
        MDC.put("traceId", expectedTraceId);
        AsyncJob job;
        try {
            job = asyncJobService.enqueue(
                    JobType.SUBJECTIVE_GRADE,
                    "dlq:retry-exhaust",
                    "{\"submissionId\":7}",
                    0,
                    2,
                    Instant.now().minusSeconds(1)
            ).job();
        } finally {
            MDC.clear();
        }

        recorder.handleAction.set(j -> {
            throw new BizException(ErrorCode.AI_UPSTREAM_TIMEOUT, "upstream timeout simulated");
        });

        // Attempt 1 -> retry PENDING, no onDeadLetter yet
        assertThat(asyncJobWorker.pollAndProcessOnce("dlq-worker")).isTrue();
        assertThat(recorder.events).isEmpty();
        assertThat(repositoryPort.findById(job.jobId())).get()
                .extracting(AsyncJob::status)
                .isEqualTo(JobStatus.PENDING);

        // Attempt 2 -> DEAD_LETTER + onDeadLetter invoked
        jdbcTemplate.update("UPDATE async_jobs SET next_run_at = NOW() - INTERVAL '1 second' WHERE job_id = ?", job.jobId());
        assertThat(asyncJobWorker.pollAndProcessOnce("dlq-worker")).isTrue();

        assertThat(repositoryPort.findById(job.jobId())).get()
                .extracting(AsyncJob::status)
                .isEqualTo(JobStatus.DEAD_LETTER);
        assertThat(recorder.events).hasSize(1);
        DeadLetterEvent event = recorder.events.getFirst();
        assertThat(event.jobId()).isEqualTo(job.jobId());
        assertThat(event.errorCode()).isEqualTo(ErrorCode.AI_UPSTREAM_TIMEOUT.code());
        assertThat(event.errorMessage()).contains("upstream timeout simulated");
        assertThat(event.mdcTraceId()).isEqualTo(expectedTraceId);
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void shouldInvokeOnDeadLetterOnExpiredLeaseReclaimAndIsolateCallbackExceptions() {
        // Job 1: maxAttempts=1, callback will throw RuntimeException to verify isolation
        MDC.put("traceId", "dlq-lease-trace-1");
        AsyncJob deadJob1;
        try {
            deadJob1 = asyncJobService.enqueue(
                    JobType.SUBJECTIVE_GRADE, "dlq:lease-1", "{}", 0, 1, Instant.now().minusSeconds(10)
            ).job();
        } finally {
            MDC.clear();
        }

        // Job 2: maxAttempts=1, must STILL receive its onDeadLetter callback after Job 1 throws!
        MDC.put("traceId", "dlq-lease-trace-2");
        AsyncJob deadJob2;
        try {
            deadJob2 = asyncJobService.enqueue(
                    JobType.RESOURCE_GENERATE, "dlq:lease-2", "{}", 0, 1, Instant.now().minusSeconds(5)
            ).job();
        } finally {
            MDC.clear();
        }

        // Job 3: maxAttempts=3, lease expires on attempt 1 -> goes to PENDING (must NOT trigger onDeadLetter)
        AsyncJob retryableLeaseJob = asyncJobService.enqueue(
                JobType.RESOURCE_GENERATE, "dlq:lease-retry", "{}", 0, 3, Instant.now().minusSeconds(1)
        ).job();

        assertThat(repositoryPort.claimNextPendingJob("crash-1", Duration.ofSeconds(60))).isPresent();
        assertThat(repositoryPort.claimNextPendingJob("crash-2", Duration.ofSeconds(60))).isPresent();
        assertThat(repositoryPort.claimNextPendingJob("crash-3", Duration.ofSeconds(60))).isPresent();

        jdbcTemplate.update("UPDATE async_jobs SET lease_until = NOW() - INTERVAL '30 seconds' WHERE job_id = ?", deadJob1.jobId());
        jdbcTemplate.update("UPDATE async_jobs SET lease_until = NOW() - INTERVAL '20 seconds' WHERE job_id = ?", deadJob2.jobId());
        jdbcTemplate.update("UPDATE async_jobs SET lease_until = NOW() - INTERVAL '10 seconds' WHERE job_id = ?", retryableLeaseJob.jobId());

        recorder.deadLetterHook.set(j -> {
            if (j.jobId() == deadJob1.jobId()) {
                throw new IllegalStateException("Simulated downstream failure in onDeadLetter for job 1");
            }
        });

        int reclaimedCount = asyncJobWorker.reclaimExpiredLeases();
        assertThat(reclaimedCount).isEqualTo(3);

        assertThat(repositoryPort.findById(deadJob1.jobId())).get().extracting(AsyncJob::status).isEqualTo(JobStatus.DEAD_LETTER);
        assertThat(repositoryPort.findById(deadJob2.jobId())).get().extracting(AsyncJob::status).isEqualTo(JobStatus.DEAD_LETTER);
        assertThat(repositoryPort.findById(retryableLeaseJob.jobId())).get().extracting(AsyncJob::status).isEqualTo(JobStatus.PENDING);

        // Both DEAD_LETTER jobs triggered onDeadLetter despite Job 1 throwing; retryable job did NOT
        assertThat(recorder.events).hasSize(2);
        assertThat(recorder.events)
                .extracting(DeadLetterEvent::jobId)
                .containsExactlyInAnyOrder(deadJob1.jobId(), deadJob2.jobId());
        assertThat(recorder.events)
                .filteredOn(e -> e.jobId() == deadJob1.jobId())
                .first()
                .satisfies(e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.JOB_LEASE_EXPIRED.code());
                    assertThat(e.mdcTraceId()).isEqualTo("dlq-lease-trace-1");
                });
        assertThat(recorder.events)
                .filteredOn(e -> e.jobId() == deadJob2.jobId())
                .first()
                .satisfies(e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.JOB_LEASE_EXPIRED.code());
                    assertThat(e.mdcTraceId()).isEqualTo("dlq-lease-trace-2");
                });
        assertThat(MDC.get("traceId")).isNull();
    }
}
