package com.evora.client;

import com.evora.domain.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class EvoraWorker {
    private static final Logger log = LoggerFactory.getLogger(EvoraWorker.class);

    private final EvoraClient client;
    private final String workerId;
    private final String queue;
    private final int concurrency;
    private final long pollIntervalMs;
    private final EvoraJobHandler jobHandler;

    private final ExecutorService workerThreadPool;
    private final ScheduledExecutorService heartbeatScheduler;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private EvoraWorker(Builder builder) {
        this.client = builder.client;
        this.workerId = builder.workerId != null ? builder.workerId : "worker-" + UUID.randomUUID().toString().substring(0, 8);
        this.queue = builder.queue != null ? builder.queue : "default";
        this.concurrency = Math.max(1, builder.concurrency);
        this.pollIntervalMs = Math.max(100, builder.pollIntervalMs);
        this.jobHandler = builder.jobHandler;

        this.workerThreadPool = Executors.newFixedThreadPool(concurrency, r -> {
            Thread t = new Thread(r, "evora-worker-thread-" + workerId);
            t.setDaemon(true);
            return t;
        });

        this.heartbeatScheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "evora-heartbeat-thread-" + workerId);
            t.setDaemon(true);
            return t;
        });
    }

    public static Builder builder() {
        return new Builder();
    }

    public synchronized void start() {
        if (running.get()) return;
        running.set(true);
        log.info("[EvoraWorker] Worker '{}' started listening on queue '{}' (concurrency: {})", workerId, queue, concurrency);

        for (int i = 0; i < concurrency; i++) {
            workerThreadPool.submit(this::pollLoop);
        }
    }

    private void pollLoop() {
        while (running.get()) {
            try {
                Optional<Job> optionalJob = client.pollNextJob(workerId, queue);
                if (optionalJob.isPresent()) {
                    Job job = optionalJob.get();
                    processJobWithHeartbeat(job);
                } else {
                    Thread.sleep(pollIntervalMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("[EvoraWorker] Error polling job on queue '{}': {}", queue, e.getMessage());
                try {
                    Thread.sleep(pollIntervalMs * 2);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void processJobWithHeartbeat(Job job) {
        String jobId = job.getId().toString();
        long leaseVersion = job.getLeaseVersion();
        log.info("[EvoraWorker] [{}] Claimed job ID {} (lease_version {})", workerId, jobId, leaseVersion);

        Thread executionThread = Thread.currentThread();
        AtomicBoolean leaseLost = new AtomicBoolean(false);

        // Schedule periodic heartbeat every 15 seconds
        ScheduledFuture<?> heartbeatTask = heartbeatScheduler.scheduleAtFixedRate(() -> {
            try {
                EvoraClient.HeartbeatResult hb = client.heartbeat(jobId, workerId, leaseVersion);
                if (hb == EvoraClient.HeartbeatResult.EVICTED) {
                    leaseLost.set(true);
                    log.warn("[EvoraWorker] [{}] Lease evicted for job ID {} (lease_version {}); interrupting handler", workerId, jobId, leaseVersion);
                    executionThread.interrupt();
                } else if (hb == EvoraClient.HeartbeatResult.TRANSIENT_ERROR) {
                    log.warn("[EvoraWorker] [{}] Transient heartbeat error for job ID {} (lease_version {}); keeping job alive", workerId, jobId, leaseVersion);
                } else {
                    log.debug("[EvoraWorker] [{}] Heartbeat renewed for job ID {} (lease_version {})", workerId, jobId, leaseVersion);
                }
            } catch (Exception e) {
                log.error("[EvoraWorker] [{}] Heartbeat failed for job ID {}: {}", workerId, jobId, e.getMessage());
            }
        }, 15, 15, TimeUnit.SECONDS);

        try {
            JobResult result = jobHandler.handle(job);
            heartbeatTask.cancel(false);

            if (leaseLost.get()) {
                log.warn("[EvoraWorker] [{}] Discarding result for evicted job ID {} (lease_version {})", workerId, jobId, leaseVersion);
                return;
            }

            if (result.isSuccess()) {
                boolean completed = client.complete(jobId, workerId, leaseVersion);
                if (completed) {
                    log.info("[EvoraWorker] [{}] Successfully completed job ID {} (lease_version {})", workerId, jobId, leaseVersion);
                } else {
                    log.warn("[EvoraWorker] [{}] Completion rejected for job ID {} (lease_version {})", workerId, jobId, leaseVersion);
                }
            } else {
                boolean failed = client.fail(jobId, workerId, leaseVersion, result.getError());
                if (failed) {
                    log.warn("[EvoraWorker] [{}] Failed job ID {} (lease_version {}): {}", workerId, jobId, leaseVersion, result.getError());
                } else {
                    log.warn("[EvoraWorker] [{}] Failure report rejected for job ID {} (lease_version {})", workerId, jobId, leaseVersion);
                }
            }
        } catch (Exception e) {
            heartbeatTask.cancel(false);
            if (leaseLost.get()) {
                log.warn("[EvoraWorker] [{}] Handler aborted after lease eviction for job ID {} (lease_version {})", workerId, jobId, leaseVersion);
                return;
            }
            log.error("[EvoraWorker] [{}] Exception executing job ID {} (lease_version {}): {}", workerId, jobId, leaseVersion, e.getMessage(), e);
            try {
                boolean failed = client.fail(jobId, workerId, leaseVersion, e.getMessage());
                if (!failed) {
                    log.warn("[EvoraWorker] [{}] Failure report rejected for job ID {} (lease_version {})", workerId, jobId, leaseVersion);
                }
            } catch (Exception ex) {
                log.error("[EvoraWorker] [{}] Failed to report error status for job ID {}", workerId, jobId, ex);
            }
        } finally {
            heartbeatTask.cancel(false);
            if (running.get()) {
                Thread.interrupted(); // clear eviction/handler interrupt so pollLoop does not die
            }
        }
    }

    public synchronized void stop() {
        if (!running.get()) return;
        running.set(false);
        log.info("[EvoraWorker] Stopping worker '{}'...", workerId);

        workerThreadPool.shutdown();
        heartbeatScheduler.shutdown();
        try {
            if (!workerThreadPool.awaitTermination(5, TimeUnit.SECONDS)) {
                workerThreadPool.shutdownNow();
            }
            if (!heartbeatScheduler.awaitTermination(3, TimeUnit.SECONDS)) {
                heartbeatScheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            workerThreadPool.shutdownNow();
            heartbeatScheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("[EvoraWorker] Worker '{}' stopped cleanly.", workerId);
    }

    public String getWorkerId() {
        return workerId;
    }

    public String getQueue() {
        return queue;
    }

    public boolean isRunning() {
        return running.get();
    }

    public static class Builder {
        private EvoraClient client;
        private String workerId;
        private String queue = "default";
        private int concurrency = 2;
        private long pollIntervalMs = 500;
        private EvoraJobHandler jobHandler;

        public Builder client(EvoraClient client) {
            this.client = client;
            return this;
        }

        public Builder workerId(String workerId) {
            this.workerId = workerId;
            return this;
        }

        public Builder queue(String queue) {
            this.queue = queue;
            return this;
        }

        public Builder concurrency(int concurrency) {
            this.concurrency = concurrency;
            return this;
        }

        public Builder pollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
            return this;
        }

        public Builder handler(EvoraJobHandler jobHandler) {
            this.jobHandler = jobHandler;
            return this;
        }

        public EvoraWorker build() {
            if (client == null) {
                throw new IllegalArgumentException("EvoraClient must be specified");
            }
            if (jobHandler == null) {
                throw new IllegalArgumentException("EvoraJobHandler must be specified");
            }
            return new EvoraWorker(this);
        }
    }
}
