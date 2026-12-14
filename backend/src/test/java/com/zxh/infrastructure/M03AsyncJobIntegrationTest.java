package com.zxh.infrastructure;

import com.zxh.application.job.AsyncJobHandler;
import com.zxh.application.job.AsyncJobProperties;
import com.zxh.application.job.AsyncJobService;
import com.zxh.application.job.AsyncJobWorker;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.job.AsyncJob;
import com.zxh.domain.job.EnqueueResult;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(properties = {
        "zxh.async-jobs.scheduler.enabled=false"
})
class M03AsyncJobIntegrationTest {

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
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.timeout", () -> "2s");
    }

    @TestConfiguration
    static class TestHandlersConfig {

        @Bean
        TestHandlerRouter testHandlerRouter() {
            return new TestHandlerRouter();
        }

        @Bean
        AsyncJobHandler materialParseTestHandler(TestHandlerRouter router) {
            return new AsyncJobHandler() {
                @Override
                public JobType supportedType() {
                    return JobType.MATERIAL_PARSE;
                }

                @Override
                public void handle(AsyncJob job) {
                    router.dispatch(job);
                }
            };
        }

        @Bean
        AsyncJobHandler subjectiveGradeTestHandler(TestHandlerRouter router) {
            return new AsyncJobHandler() {
                @Override
                public JobType supportedType() {
                    return JobType.SUBJECTIVE_GRADE;
                }

                @Override
                public void handle(AsyncJob job) {
                    router.dispatch(job);
                }
            };
        }
    }

    static final class TestHandlerRouter {
        private final AtomicReference<Consumer<AsyncJob>> action = new AtomicReference<>(job -> {});

        void setAction(Consumer<AsyncJob> consumer) {
            action.set(consumer);
        }

        void reset() {
            action.set(job -> {});
        }

        void dispatch(AsyncJob job) {
            action.get().accept(job);
        }
    }

    private final AsyncJobService asyncJobService;
    private final AsyncJobWorker asyncJobWorker;
    private final AsyncJobRepositoryPort repositoryPort;
    private final AsyncJobProperties properties;
    private final JdbcTemplate jdbcTemplate;
    private final TestHandlerRouter handlerRouter;

    @Autowired
    M03AsyncJobIntegrationTest(
            AsyncJobService asyncJobService,
            AsyncJobWorker asyncJobWorker,
            AsyncJobRepositoryPort repositoryPort,
            AsyncJobProperties properties,
            JdbcTemplate jdbcTemplate,
            TestHandlerRouter handlerRouter
    ) {
        this.asyncJobService = asyncJobService;
        this.asyncJobWorker = asyncJobWorker;
        this.repositoryPort = repositoryPort;
        this.properties = properties;
        this.jdbcTemplate = jdbcTemplate;
        this.handlerRouter = handlerRouter;
    }

    @BeforeEach
    void cleanQueueAndResetHandler() {
        jdbcTemplate.execute("TRUNCATE TABLE async_jobs RESTART IDENTITY");
        handlerRouter.reset();
        MDC.clear();
    }

    @Test
    void shouldDeduplicateActiveJobsAndAllowReEnqueueAfterTerminalState() {
        assertThat(properties.maxConcurrency()).isBetween(1, 2);
        assertThat(properties.scheduler().enabled()).isFalse();

        String bizKey = "material:1001";
        EnqueueResult first = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE,
                bizKey,
                "{\"materialId\":1001}"
        );
        assertThat(first.created()).isTrue();
        assertThat(first.job().status()).isEqualTo(JobStatus.PENDING);

        // Duplicate while PENDING -> returns same job with created=false
        EnqueueResult dupWhilePending = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE,
                bizKey,
                "{\"materialId\":1001,\"retry\":true}"
        );
        assertThat(dupWhilePending.created()).isFalse();
        assertThat(dupWhilePending.job().jobId()).isEqualTo(first.job().jobId());
        assertThat(countJobsForBizKey(JobType.MATERIAL_PARSE, bizKey)).isEqualTo(1);

        // Claim -> RUNNING, duplicate while RUNNING -> still returns same job with created=false
        Optional<AsyncJob> claimed = repositoryPort.claimNextPendingJob("worker-dedup", Duration.ofSeconds(60));
        assertThat(claimed).isPresent();
        assertThat(claimed.get().status()).isEqualTo(JobStatus.RUNNING);

        EnqueueResult dupWhileRunning = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE,
                bizKey,
                "{\"materialId\":1001}"
        );
        assertThat(dupWhileRunning.created()).isFalse();
        assertThat(dupWhileRunning.job().jobId()).isEqualTo(first.job().jobId());
        assertThat(countJobsForBizKey(JobType.MATERIAL_PARSE, bizKey)).isEqualTo(1);

        // Complete -> SUCCEEDED, re-enqueue creates a fresh job
        asyncJobWorker.executeClaimedJob(claimed.get(), "worker-dedup");
        assertThat(repositoryPort.findById(first.job().jobId()))
                .get()
                .extracting(AsyncJob::status)
                .isEqualTo(JobStatus.SUCCEEDED);

        EnqueueResult afterSucceeded = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE,
                bizKey,
                "{\"materialId\":1001,\"round\":2}"
        );
        assertThat(afterSucceeded.created()).isTrue();
        assertThat(afterSucceeded.job().jobId()).isGreaterThan(first.job().jobId());
        assertThat(countJobsForBizKey(JobType.MATERIAL_PARSE, bizKey)).isEqualTo(2);

        // Fail -> FAILED, re-enqueue also creates a fresh job
        handlerRouter.setAction(job -> {
            throw new BizException(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED, "no selectable text");
        });
        assertThat(asyncJobWorker.pollAndProcessOnce("worker-dedup-fail")).isTrue();
        assertThat(repositoryPort.findById(afterSucceeded.job().jobId()))
                .get()
                .extracting(AsyncJob::status)
                .isEqualTo(JobStatus.FAILED);

        EnqueueResult afterFailed = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE,
                bizKey,
                "{\"materialId\":1001,\"round\":3}"
        );
        assertThat(afterFailed.created()).isTrue();
        assertThat(afterFailed.job().jobId()).isGreaterThan(afterSucceeded.job().jobId());
        assertThat(countJobsForBizKey(JobType.MATERIAL_PARSE, bizKey)).isEqualTo(3);
    }

    @Test
    void shouldClaimDistinctJobsConcurrentlyWithSkipLockedAndHonorPriorityOrdering() throws Exception {
        Instant base = Instant.now().minusSeconds(60);
        // Enqueue 5 due jobs with different priorities & nextRunAt, plus 1 future job that must not be claimed.
        AsyncJob lowEarly = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "order:low-early", "{}", 1, 3, base.plusSeconds(5)
        ).job();
        AsyncJob high = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "order:high", "{}", 10, 3, base.plusSeconds(30)
        ).job();
        AsyncJob midEarly = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "order:mid-early", "{}", 5, 3, base.plusSeconds(10)
        ).job();
        AsyncJob midLate = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "order:mid-late", "{}", 5, 3, base.plusSeconds(20)
        ).job();
        AsyncJob lowLate = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "order:low-late", "{}", 1, 3, base.plusSeconds(25)
        ).job();
        AsyncJob futureJob = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "order:future", "{}", 99, 3, Instant.now().plusSeconds(120)
        ).job();

        // Part A: deterministic priority DESC, next_run_at ASC verification
        List<Long> sequentialOrder = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Optional<AsyncJob> claimed = repositoryPort.claimNextPendingJob("seq-worker", Duration.ofSeconds(60));
            assertThat(claimed).isPresent();
            sequentialOrder.add(claimed.get().jobId());
        }
        assertThat(repositoryPort.claimNextPendingJob("seq-worker", Duration.ofSeconds(60))).isEmpty();
        assertThat(sequentialOrder).containsExactly(
                high.jobId(),
                midEarly.jobId(),
                midLate.jobId(),
                lowEarly.jobId(),
                lowLate.jobId()
        );
        assertThat(repositoryPort.findById(futureJob.jobId()))
                .get()
                .extracting(AsyncJob::status)
                .isEqualTo(JobStatus.PENDING);

        // Reset the 5 jobs back to PENDING for concurrent 8-thread SKIP LOCKED race
        jdbcTemplate.execute("TRUNCATE TABLE async_jobs RESTART IDENTITY");
        List<Long> enqueuedIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            enqueuedIds.add(asyncJobService.enqueue(
                    JobType.MATERIAL_PARSE, "race:" + i, "{\"idx\":" + i + "}", i, 3, base.plusSeconds(i)
            ).job().jobId());
        }

        int threadCount = 8;
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        List<AsyncJob> claimedJobs = new ArrayList<>();
        int emptyClaims = 0;

        try (ExecutorService pool = Executors.newFixedThreadPool(threadCount)) {
            List<Callable<Optional<AsyncJob>>> tasks = new ArrayList<>();
            for (int i = 0; i < threadCount; i++) {
                final String workerId = "race-worker-" + i;
                tasks.add(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return repositoryPort.claimNextPendingJob(workerId, Duration.ofSeconds(60));
                });
            }
            List<Future<Optional<AsyncJob>>> futures = new ArrayList<>();
            for (Callable<Optional<AsyncJob>> task : tasks) {
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (Future<Optional<AsyncJob>> future : futures) {
                Optional<AsyncJob> result = future.get(10, TimeUnit.SECONDS);
                if (result.isPresent()) {
                    claimedJobs.add(result.get());
                } else {
                    emptyClaims++;
                }
            }
        }

        assertThat(claimedJobs).hasSize(5);
        assertThat(emptyClaims).isEqualTo(3);

        Set<Long> claimedIds = new HashSet<>();
        for (AsyncJob job : claimedJobs) {
            assertThat(claimedIds.add(job.jobId())).isTrue();
            assertThat(job.status()).isEqualTo(JobStatus.RUNNING);
            assertThat(job.attemptCount()).isEqualTo(1);
            assertThat(job.lockedBy()).startsWith("race-worker-");
        }
        assertThat(claimedIds).containsExactlyInAnyOrderElementsOf(enqueuedIds);
    }

    @Test
    void shouldReclaimExpiredLeaseAndAllowHealthyWorkerToFinish() {
        AsyncJob created = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "lease:reclaim", "{\"doc\":1}"
        ).job();

        Optional<AsyncJob> claimed = repositoryPort.claimNextPendingJob("crashed-worker", Duration.ofSeconds(60));
        assertThat(claimed).isPresent();
        assertThat(claimed.get().attemptCount()).isEqualTo(1);

        // Simulate worker crash: lease expired 5 seconds ago
        jdbcTemplate.update(
                "UPDATE async_jobs SET lease_until = NOW() - INTERVAL '5 seconds' WHERE job_id = ?",
                created.jobId()
        );

        int reclaimed = asyncJobWorker.reclaimExpiredLeases();
        assertThat(reclaimed).isEqualTo(1);

        AsyncJob afterReclaim = repositoryPort.findById(created.jobId()).orElseThrow();
        assertThat(afterReclaim.status()).isEqualTo(JobStatus.PENDING);
        assertThat(afterReclaim.lockedBy()).isNull();
        assertThat(afterReclaim.leaseUntil()).isNull();
        assertThat(afterReclaim.attemptCount()).isEqualTo(1);
        assertThat(afterReclaim.lastErrorCode()).isEqualTo(ErrorCode.JOB_LEASE_EXPIRED.code());

        // Make retry immediately due without sleeping
        makeJobImmediatelyDue(created.jobId());

        AtomicInteger executed = new AtomicInteger();
        handlerRouter.setAction(job -> executed.incrementAndGet());

        assertThat(asyncJobWorker.pollAndProcessOnce("healthy-worker")).isTrue();
        assertThat(executed.get()).isEqualTo(1);

        AsyncJob finished = repositoryPort.findById(created.jobId()).orElseThrow();
        assertThat(finished.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(finished.attemptCount()).isEqualTo(2);
        assertThat(finished.lockedBy()).isNull();
        assertThat(finished.leaseUntil()).isNull();
        assertThat(finished.lastErrorCode()).isNull();

        // Also verify expired lease with exhausted maxAttempts moves to DEAD_LETTER
        AsyncJob singleAttemptJob = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "lease:exhausted", "{}", 0, 1, Instant.now().minusSeconds(1)
        ).job();
        assertThat(repositoryPort.claimNextPendingJob("crashed-worker-2", Duration.ofSeconds(60))).isPresent();
        jdbcTemplate.update(
                "UPDATE async_jobs SET lease_until = NOW() - INTERVAL '5 seconds' WHERE job_id = ?",
                singleAttemptJob.jobId()
        );
        assertThat(asyncJobWorker.reclaimExpiredLeases()).isEqualTo(1);
        AsyncJob deadLettered = repositoryPort.findById(singleAttemptJob.jobId()).orElseThrow();
        assertThat(deadLettered.status()).isEqualTo(JobStatus.DEAD_LETTER);
        assertThat(deadLettered.lastErrorCode()).isEqualTo(ErrorCode.JOB_LEASE_EXPIRED.code());
    }

    @Test
    void shouldRejectStaleZombieWorkerCompletionViaFencingCas() {
        AsyncJob created = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "fencing:zombie", "{\"doc\":2}"
        ).job();

        AsyncJob zombieJob = repositoryPort.claimNextPendingJob("zombie-worker", Duration.ofSeconds(60))
                .orElseThrow();
        assertThat(zombieJob.attemptCount()).isEqualTo(1);

        // Expire lease, reclaim, and let new worker claim attempt #2
        jdbcTemplate.update(
                "UPDATE async_jobs SET lease_until = NOW() - INTERVAL '5 seconds' WHERE job_id = ?",
                created.jobId()
        );
        assertThat(asyncJobWorker.reclaimExpiredLeases()).isEqualTo(1);
        makeJobImmediatelyDue(created.jobId());

        AsyncJob newWorkerJob = repositoryPort.claimNextPendingJob("new-worker", Duration.ofSeconds(60))
                .orElseThrow();
        assertThat(newWorkerJob.attemptCount()).isEqualTo(2);
        assertThat(newWorkerJob.lockedBy()).isEqualTo("new-worker");

        // Zombie worker wakes up and tries to markSucceeded using stale (workerId, attemptCount=1)
        boolean staleCasUpdated = repositoryPort.markSucceeded(
                zombieJob.jobId(),
                "zombie-worker",
                zombieJob.attemptCount()
        );
        assertThat(staleCasUpdated).isFalse();

        // Even running executeClaimedJob with stale job snapshot must not overwrite new-worker's RUNNING state
        asyncJobWorker.executeClaimedJob(zombieJob, "zombie-worker");
        AsyncJob stillOwnedByNewWorker = repositoryPort.findById(created.jobId()).orElseThrow();
        assertThat(stillOwnedByNewWorker.status()).isEqualTo(JobStatus.RUNNING);
        assertThat(stillOwnedByNewWorker.lockedBy()).isEqualTo("new-worker");
        assertThat(stillOwnedByNewWorker.attemptCount()).isEqualTo(2);

        // New worker completes normally
        asyncJobWorker.executeClaimedJob(newWorkerJob, "new-worker");
        AsyncJob finalState = repositoryPort.findById(created.jobId()).orElseThrow();
        assertThat(finalState.status()).isEqualTo(JobStatus.SUCCEEDED);
        assertThat(finalState.lockedBy()).isNull();
        assertThat(finalState.leaseUntil()).isNull();
        assertThat(finalState.attemptCount()).isEqualTo(2);
    }

    @Test
    void shouldPropagateMdcTraceIdAcrossAsyncExecutionAndClearAfterwards() throws Exception {
        String expectedTraceId = "m03-trace-propagation-9f8e7d6c";
        MDC.put("traceId", expectedTraceId);
        AsyncJob enqueued;
        try {
            enqueued = asyncJobService.enqueue(
                    JobType.SUBJECTIVE_GRADE, "grade:trace-1", "{\"submissionId\":42}"
            ).job();
        } finally {
            MDC.clear();
        }
        assertThat(enqueued.traceId()).isEqualTo(expectedTraceId);

        AtomicReference<String> handlerObservedTraceId = new AtomicReference<>();
        handlerRouter.setAction(job -> handlerObservedTraceId.set(MDC.get("traceId")));

        // Run worker on a separate virtual thread with stale MDC to verify restoration and cleanup
        AtomicReference<String> postRunTraceId = new AtomicReference<>();
        try (ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            vt.submit(() -> {
                MDC.put("traceId", "stale-previous-thread-trace");
                assertThat(asyncJobWorker.pollAndProcessOnce("mdc-worker")).isTrue();
                postRunTraceId.set(MDC.get("traceId"));
            }).get(10, TimeUnit.SECONDS);
        }

        assertThat(handlerObservedTraceId.get()).isEqualTo(expectedTraceId);
        assertThat(postRunTraceId.get()).isNull();

        // Also verify MDC is cleared even when handler throws
        AsyncJob failJob = asyncJobService.enqueue(
                JobType.SUBJECTIVE_GRADE, "grade:trace-fail", "{\"submissionId\":43}"
        ).job();
        assertThat(failJob.traceId()).isNotBlank();

        handlerRouter.setAction(job -> {
            assertThat(MDC.get("traceId")).isEqualTo(failJob.traceId());
            throw new BizException(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED, "bad input");
        });
        assertThat(asyncJobWorker.pollAndProcessOnce("mdc-worker-fail")).isTrue();
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void shouldRouteRetryableAndNonRetryableBizExceptionsAccurately() {
        // 1) Retryable BizException -> exponential backoff retries until DEAD_LETTER
        AsyncJob retryableJob = asyncJobService.enqueue(
                JobType.SUBJECTIVE_GRADE, "retryable:timeout", "{}", 0, 3, Instant.now().minusSeconds(1)
        ).job();

        AtomicInteger retryableAttempts = new AtomicInteger();
        handlerRouter.setAction(job -> {
            retryableAttempts.incrementAndGet();
            throw new BizException(ErrorCode.AI_UPSTREAM_TIMEOUT, "dashscope timed out");
        });

        // Attempt 1 -> PENDING
        assertThat(asyncJobWorker.pollAndProcessOnce("retry-worker")).isTrue();
        AsyncJob after1 = repositoryPort.findById(retryableJob.jobId()).orElseThrow();
        assertThat(after1.status()).isEqualTo(JobStatus.PENDING);
        assertThat(after1.attemptCount()).isEqualTo(1);
        assertThat(after1.lastErrorCode()).isEqualTo(ErrorCode.AI_UPSTREAM_TIMEOUT.code());
        assertThat(after1.lastErrorMessage()).contains("dashscope timed out");
        assertThat(after1.nextRunAt()).isAfter(Instant.now().plusSeconds(1));

        // Attempt 2 -> PENDING with larger backoff
        makeJobImmediatelyDue(retryableJob.jobId());
        assertThat(asyncJobWorker.pollAndProcessOnce("retry-worker")).isTrue();
        AsyncJob after2 = repositoryPort.findById(retryableJob.jobId()).orElseThrow();
        assertThat(after2.status()).isEqualTo(JobStatus.PENDING);
        assertThat(after2.attemptCount()).isEqualTo(2);
        assertThat(after2.nextRunAt()).isAfter(Instant.now().plusSeconds(properties.baseBackoffSeconds()));

        // Attempt 3 (reaches maxAttempts=3) -> DEAD_LETTER
        makeJobImmediatelyDue(retryableJob.jobId());
        assertThat(asyncJobWorker.pollAndProcessOnce("retry-worker")).isTrue();
        AsyncJob after3 = repositoryPort.findById(retryableJob.jobId()).orElseThrow();
        assertThat(after3.status()).isEqualTo(JobStatus.DEAD_LETTER);
        assertThat(after3.attemptCount()).isEqualTo(3);
        assertThat(after3.lockedBy()).isNull();
        assertThat(after3.lastErrorCode()).isEqualTo(ErrorCode.AI_UPSTREAM_TIMEOUT.code());
        assertThat(retryableAttempts.get()).isEqualTo(3);
        assertThat(asyncJobWorker.pollAndProcessOnce("retry-worker")).isFalse();

        // 2) Non-retryable BizException -> terminal FAILED on attempt 1 without retry
        AsyncJob nonRetryableJob = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "non-retryable:scanned-pdf", "{}", 0, 3, Instant.now().minusSeconds(1)
        ).job();

        AtomicInteger nonRetryableAttempts = new AtomicInteger();
        handlerRouter.setAction(job -> {
            nonRetryableAttempts.incrementAndGet();
            throw new BizException(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED, "scanned pdf image-only");
        });

        assertThat(asyncJobWorker.pollAndProcessOnce("fail-fast-worker")).isTrue();
        AsyncJob failedJob = repositoryPort.findById(nonRetryableJob.jobId()).orElseThrow();
        assertThat(failedJob.status()).isEqualTo(JobStatus.FAILED);
        assertThat(failedJob.attemptCount()).isEqualTo(1);
        assertThat(failedJob.lockedBy()).isNull();
        assertThat(failedJob.lastErrorCode()).isEqualTo(ErrorCode.MATERIAL_SCANNED_PDF_UNSUPPORTED.code());
        assertThat(failedJob.lastErrorMessage()).contains("scanned pdf image-only");
        assertThat(nonRetryableAttempts.get()).isEqualTo(1);
        assertThat(asyncJobWorker.pollAndProcessOnce("fail-fast-worker")).isFalse();
    }

    @Test
    void shouldTreatUnexpectedRuntimeExceptionAsRetryableUntilDeadLetterAndFailMissingHandler() {
        AsyncJob runtimeErrJob = asyncJobService.enqueue(
                JobType.MATERIAL_PARSE, "runtime:npe", "{}", 0, 2, Instant.now().minusSeconds(1)
        ).job();

        handlerRouter.setAction(job -> {
            throw new IllegalStateException("transient socket reset");
        });

        // Attempt 1 -> PENDING (retryable SYS_INTERNAL_ERROR)
        assertThat(asyncJobWorker.pollAndProcessOnce("runtime-worker")).isTrue();
        AsyncJob after1 = repositoryPort.findById(runtimeErrJob.jobId()).orElseThrow();
        assertThat(after1.status()).isEqualTo(JobStatus.PENDING);
        assertThat(after1.attemptCount()).isEqualTo(1);
        assertThat(after1.lastErrorCode()).isEqualTo(ErrorCode.SYS_INTERNAL_ERROR.code());
        assertThat(after1.lastErrorMessage()).contains("IllegalStateException").contains("transient socket reset");

        // Attempt 2 -> DEAD_LETTER
        makeJobImmediatelyDue(runtimeErrJob.jobId());
        assertThat(asyncJobWorker.pollAndProcessOnce("runtime-worker")).isTrue();
        AsyncJob after2 = repositoryPort.findById(runtimeErrJob.jobId()).orElseThrow();
        assertThat(after2.status()).isEqualTo(JobStatus.DEAD_LETTER);
        assertThat(after2.attemptCount()).isEqualTo(2);
        assertThat(after2.lastErrorCode()).isEqualTo(ErrorCode.SYS_INTERNAL_ERROR.code());

        // Missing handler for RESOURCE_GENERATE -> immediate FAILED
        AsyncJob missingHandlerJob = asyncJobService.enqueue(
                JobType.RESOURCE_GENERATE, "missing-handler:1", "{}", 0, 3, Instant.now().minusSeconds(1)
        ).job();
        assertThat(asyncJobWorker.pollAndProcessOnce("missing-handler-worker")).isTrue();
        AsyncJob failedMissing = repositoryPort.findById(missingHandlerJob.jobId()).orElseThrow();
        assertThat(failedMissing.status()).isEqualTo(JobStatus.FAILED);
        assertThat(failedMissing.attemptCount()).isEqualTo(1);
        assertThat(failedMissing.lastErrorCode()).isEqualTo(ErrorCode.SYS_INTERNAL_ERROR.code());

        // 2C2G hard cap validation
        assertThatThrownBy(() -> new AsyncJobProperties(3, 1000, 10000, 60, 5, 300, 3, new AsyncJobProperties.Scheduler(true)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncJobProperties(0, 1000, 10000, 60, 5, 300, 3, new AsyncJobProperties.Scheduler(true)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private int countJobsForBizKey(JobType jobType, String bizKey) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM async_jobs WHERE job_type = ? AND biz_key = ?",
                Integer.class,
                jobType.name(),
                bizKey
        );
        return count != null ? count : 0;
    }

    private void makeJobImmediatelyDue(long jobId) {
        jdbcTemplate.update(
                "UPDATE async_jobs SET next_run_at = NOW() - INTERVAL '1 second' WHERE job_id = ?",
                jobId
        );
    }
}
