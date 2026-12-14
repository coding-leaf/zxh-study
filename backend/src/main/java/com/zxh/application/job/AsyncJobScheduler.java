package com.zxh.application.job;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(
        prefix = "zxh.async-jobs.scheduler",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class AsyncJobScheduler {

    private static final Logger log = LoggerFactory.getLogger(AsyncJobScheduler.class);

    private final AsyncJobWorker worker;
    private final AsyncJobProperties properties;
    private final Semaphore concurrencySemaphore;
    private final ExecutorService virtualThreadExecutor;
    private volatile boolean shuttingDown;

    public AsyncJobScheduler(AsyncJobWorker worker, AsyncJobProperties properties) {
        this.worker = worker;
        this.properties = properties;
        this.concurrencySemaphore = new Semaphore(properties.maxConcurrency());
        this.virtualThreadExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    @Scheduled(fixedDelayString = "${zxh.async-jobs.poll-interval-ms:1000}")
    public void pollAndDispatch() {
        int dispatched = 0;
        while (!shuttingDown && dispatched < properties.maxConcurrency() && concurrencySemaphore.tryAcquire()) {
            dispatched++;
            try {
                virtualThreadExecutor.execute(() -> {
                    try {
                        while (!shuttingDown && worker.pollAndProcessOnce()) {
                            // Drain queued jobs under this permit without waiting for next poll tick.
                        }
                    } catch (RuntimeException ex) {
                        log.error("Unexpected error in async job virtual-thread worker loop", ex);
                    } finally {
                        concurrencySemaphore.release();
                    }
                });
            } catch (RuntimeException ex) {
                concurrencySemaphore.release();
                if (!shuttingDown) {
                    log.warn("Failed to submit async job task to virtual-thread executor", ex);
                }
                break;
            }
        }
    }

    @Scheduled(fixedDelayString = "${zxh.async-jobs.reclaim-interval-ms:10000}")
    public void reclaimExpiredLeases() {
        if (shuttingDown) {
            return;
        }
        worker.reclaimExpiredLeases();
    }

    @PreDestroy
    public void shutdown() {
        shuttingDown = true;
        virtualThreadExecutor.shutdown();
        try {
            if (!virtualThreadExecutor.awaitTermination(15, TimeUnit.SECONDS)) {
                log.warn("Timed out waiting for async job virtual threads; invoking shutdownNow");
                virtualThreadExecutor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            virtualThreadExecutor.shutdownNow();
        }
    }
}
