package com.evora.client;

import com.evora.domain.Job;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class EvoraWorkerTest {

    @Test
    void transientHeartbeatErrorDoesNotAbortHealthyJob() throws Exception {
        AtomicInteger completeCalls = new AtomicInteger(0);
        EvoraClient fakeClient = new EvoraClient("http://localhost:8080") {
            @Override
            public HeartbeatResult heartbeat(String jobId, String workerId, long leaseVersion) {
                return HeartbeatResult.TRANSIENT_ERROR;
            }

            @Override
            public boolean complete(String jobId, String workerId, long leaseVersion) {
                completeCalls.incrementAndGet();
                return true;
            }
        };

        Job job = new Job();
        job.setId(UUID.randomUUID());
        job.setQueue("default");
        job.setAttemptCount(1);
        job.setLeaseVersion(1L);

        EvoraWorker worker = EvoraWorker.builder()
                .client(fakeClient)
                .workerId("w-transient")
                .concurrency(1)
                .handler(j -> {
                    // Simulate work while checking thread is NOT interrupted
                    assertFalse(Thread.currentThread().isInterrupted());
                    return JobResult.success();
                })
                .build();

        // Invoke processJobWithHeartbeat directly via reflection after checking heartbeat enum
        assertEquals(EvoraClient.HeartbeatResult.TRANSIENT_ERROR,
                fakeClient.heartbeat(job.getId().toString(), "w-transient", 1L));

        Method m = EvoraWorker.class.getDeclaredMethod("processJobWithHeartbeat", Job.class);
        m.setAccessible(true);
        m.invoke(worker, job);

        assertEquals(1, completeCalls.get());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void pollThreadClearsInterruptFlagWhenHandlerReturnsNormallyAfterEviction() throws Exception {
        AtomicInteger pollCount = new AtomicInteger(0);
        CountDownLatch secondJobProcessed = new CountDownLatch(1);
        AtomicBoolean interruptLeakedToNextPoll = new AtomicBoolean(false);

        Job firstJob = new Job();
        firstJob.setId(UUID.randomUUID());
        firstJob.setQueue("default");
        firstJob.setAttemptCount(1);
        firstJob.setLeaseVersion(1L);

        Job secondJob = new Job();
        secondJob.setId(UUID.randomUUID());
        secondJob.setQueue("default");
        secondJob.setAttemptCount(1);
        secondJob.setLeaseVersion(1L);

        EvoraClient fakeClient = new EvoraClient("http://localhost:8080") {
            @Override
            public Optional<Job> pollNextJob(String workerId, String queue) {
                if (Thread.currentThread().isInterrupted()) {
                    interruptLeakedToNextPoll.set(true);
                }
                int n = pollCount.incrementAndGet();
                if (n == 1) return Optional.of(firstJob);
                if (n == 2) return Optional.of(secondJob);
                return Optional.empty();
            }

            @Override
            public boolean complete(String jobId, String workerId, long leaseVersion) {
                return true;
            }
        };

        EvoraWorker worker = EvoraWorker.builder()
                .client(fakeClient)
                .workerId("w-interrupt")
                .concurrency(1)
                .pollIntervalMs(100)
                .handler(j -> {
                    if (j.getId().equals(firstJob.getId())) {
                        // Simulate eviction interrupt while handler still returns normally
                        Thread.currentThread().interrupt();
                        return JobResult.success();
                    }
                    secondJobProcessed.countDown();
                    return JobResult.success();
                })
                .build();

        worker.start();
        try {
            assertTrue(secondJobProcessed.await(3, TimeUnit.SECONDS),
                    "Poll thread must survive and process the second job");
            assertFalse(interruptLeakedToNextPoll.get(),
                    "Interrupt flag must not leak into subsequent pollNextJob calls");
        } finally {
            worker.stop();
            Thread.interrupted(); // ensure JUnit thread is clean
        }
    }
}
