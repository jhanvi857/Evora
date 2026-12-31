package com.evora.api.http;

import com.evora.client.EvoraClient;
import com.evora.client.JobRequest;
import com.evora.domain.Job;
import com.evora.domain.JobStatus;
import com.evora.domain.JobSubmitResult;
import com.evora.handler.SubmitJobCommandHandler;
import com.evora.lifecycle.JobLifecycleManager;
import com.evora.store.PostgresJobStore;
import com.evora.worker.PriorityWorkerDispatcher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

public class HttpServerIntegrationTest {
    private static final String API_KEY = "test-api-key";
    private static final String ADMIN_KEY = "test-admin-key";

    private static HttpServer server;
    private static int port;
    private static InMemoryJobStore fakeStore;
    private static HttpClient rawHttp;

    @BeforeAll
    static void startServer() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        fakeStore = new InMemoryJobStore();
        SubmitJobCommandHandler submitHandler = new SubmitJobCommandHandler(fakeStore);
        PriorityWorkerDispatcher dispatcher = new PriorityWorkerDispatcher(fakeStore);
        JobLifecycleManager lifecycle = new JobLifecycleManager(fakeStore);
        ServerSecurityConfig security = new ServerSecurityConfig(API_KEY, ADMIN_KEY, false, "http://localhost:" + port, 500);

        server = new HttpServer(port, submitHandler, dispatcher, fakeStore, lifecycle, security);
        Thread t = new Thread(server::start, "test-http-server");
        t.setDaemon(true);
        t.start();

        rawHttp = HttpClient.newHttpClient();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> res = rawHttp.send(
                        HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/health")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
                Thread.sleep(50);
            }
        }
        fail("Test server did not start in time");
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void unauthenticatedRequestsAreRejectedWith401AndAdminWith403() throws Exception {
        HttpResponse<String> noAuth = rawHttp.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/system/jobs")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, noAuth.statusCode());

        HttpResponse<String> adminWithUserKey = rawHttp.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/admin/reset"))
                        .header("X-API-Key", API_KEY)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, adminWithUserKey.statusCode());
    }

    @Test
    void invalidUuidReturns400InsteadOf500() throws Exception {
        HttpResponse<String> res = rawHttp.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/jobs/not-a-uuid"))
                        .header("X-API-Key", API_KEY)
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(400, res.statusCode());
    }

    @Test
    void staticAssetsServeFromClasspath() throws Exception {
        HttpResponse<String> indexRes = rawHttp.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, indexRes.statusCode());
        assertTrue(indexRes.body().contains("Evora"));

        HttpResponse<String> scriptRes = rawHttp.send(
                HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/script.js")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, scriptRes.statusCode());
        assertTrue(scriptRes.body().contains("escapeHtml"));
    }

    @Test
    void endToEndSubmitIdempotencyCustomQueuePollAndEvictionConflict() throws Exception {
        EvoraClient client = EvoraClient.create("http://localhost:" + port, API_KEY);

        JobRequest req = JobRequest.builder()
                .queue("emails")
                .priority(1)
                .idempotencyKey("idem-e2e-1")
                .payload("{\"to\":\"a@b.com\"}")
                .build();

        Job created = client.enqueue(req);
        assertEquals("emails", created.getQueue());
        assertEquals("{\"to\":\"a@b.com\"}", created.getPayload(), "Payload must not be double-encoded");

        Job duplicate = client.enqueue(req);
        assertEquals(created.getId(), duplicate.getId());

        Optional<Job> polled = client.pollNextJob("worker-A", "emails");
        assertTrue(polled.isPresent());
        assertEquals(created.getId(), polled.get().getId());
        long leaseVersion = polled.get().getLeaseVersion();

        assertFalse(client.complete(created.getId().toString(), "worker-B", leaseVersion));
        assertFalse(client.fail(created.getId().toString(), "worker-B", leaseVersion, "err"));

        assertTrue(client.complete(created.getId().toString(), "worker-A", leaseVersion));
        assertFalse(client.complete(created.getId().toString(), "worker-A", leaseVersion), "Already completed job cannot be completed again");
    }

    @Test
    void sameWorkerIdStaleAttemptIsRejectedAfterReclaimAndDlqRetry() throws Exception {
        EvoraClient client = EvoraClient.create("http://localhost:" + port, API_KEY);

        Job created = client.enqueue(JobRequest.builder()
                .queue("fencing")
                .priority(1)
                .idempotencyKey("idem-fence-" + UUID.randomUUID())
                .payload("{\"step\":1}")
                .build());

        // Lease 1 by worker-same
        Job lease1 = client.pollNextJob("worker-same", "fencing").orElseThrow();
        assertEquals(1, lease1.getAttemptCount());
        assertEquals(1L, lease1.getLeaseVersion());

        // Simulate lease expiry & sweeper requeue, then same workerId reclaims as lease 2
        fakeStore.simulateRequeue(created.getId());
        Job lease2 = client.pollNextJob("worker-same", "fencing").orElseThrow();
        assertEquals(2, lease2.getAttemptCount());
        assertEquals(2L, lease2.getLeaseVersion());

        // Stale lease 1 from the SAME workerId must be fenced and rejected
        assertEquals(EvoraClient.HeartbeatResult.EVICTED,
                client.heartbeat(created.getId().toString(), "worker-same", 1L));
        assertFalse(client.complete(created.getId().toString(), "worker-same", 1L));
        assertFalse(client.fail(created.getId().toString(), "worker-same", 1L, "stale failure"));

        // Move to DLQ and retry: attempt_count resets to 0->1, but lease_version advances to 3!
        fakeStore.forceStatus(created.getId(), JobStatus.DLQ);
        assertTrue(fakeStore.retryDLQJob(created.getId()));
        Job lease3 = client.pollNextJob("worker-same", "fencing").orElseThrow();
        assertEquals(1, lease3.getAttemptCount());
        assertEquals(3L, lease3.getLeaseVersion());

        // Old lease 1 (which also had attempt_count=1!) must STILL be rejected
        assertFalse(client.complete(created.getId().toString(), "worker-same", 1L));

        // Active lease 3 succeeds
        assertEquals(EvoraClient.HeartbeatResult.RENEWED,
                client.heartbeat(created.getId().toString(), "worker-same", 3L));
        assertTrue(client.complete(created.getId().toString(), "worker-same", 3L));
    }

    @Test
    void queueStatsAndDlqCountUpdateOnRetryAndPurge() throws Exception {
        EvoraClient client = EvoraClient.create("http://localhost:" + port, API_KEY);
        String queue = "dlq-stats-" + UUID.randomUUID().toString().substring(0, 8);

        Job j1 = client.enqueue(JobRequest.builder().queue(queue).idempotencyKey("dlq-1-" + queue).build());
        Job j2 = client.enqueue(JobRequest.builder().queue(queue).idempotencyKey("dlq-2-" + queue).build());

        fakeStore.forceStatus(j1.getId(), JobStatus.DLQ);
        fakeStore.forceStatus(j2.getId(), JobStatus.DLQ);

        assertEquals(2L, getQueueDlqCount(queue));

        // Retry j1 -> dlq_count drops from 2 to 1
        HttpResponse<String> retryRes = rawHttp.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/jobs/" + j1.getId() + "/retry"))
                        .header("X-API-Key", API_KEY)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, retryRes.statusCode());
        assertEquals(1L, getQueueDlqCount(queue));

        // Purge remaining DLQ -> dlq_count drops from 1 to 0
        HttpResponse<String> purgeRes = rawHttp.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/jobs/dlq/purge"))
                        .header("X-API-Key", ADMIN_KEY)
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, purgeRes.statusCode());
        assertEquals(0L, getQueueDlqCount(queue));
    }

    private long getQueueDlqCount(String queue) {
        return fakeStore.getQueueStats().stream()
                .filter(m -> queue.equals(m.get("queue")))
                .mapToLong(m -> ((Number) m.get("dlq_count")).longValue())
                .findFirst()
                .orElse(0L);
    }

    private static DataSource noopDataSource() {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (p, m, a) -> null);
    }

    private static final class InMemoryJobStore extends PostgresJobStore {
        private final Map<UUID, Job> jobs = new ConcurrentHashMap<>();
        private final Map<String, UUID> byIdem = new ConcurrentHashMap<>();

        InMemoryJobStore() {
            super(noopDataSource());
        }

        synchronized void simulateRequeue(UUID jobId) {
            Job j = jobs.get(jobId);
            if (j != null) {
                j.setStatus(JobStatus.PENDING);
                j.setWorkerId(null);
            }
        }

        synchronized void forceStatus(UUID jobId, JobStatus status) {
            Job j = jobs.get(jobId);
            if (j != null) {
                j.setStatus(status);
                j.setWorkerId(null);
            }
        }

        @Override
        public synchronized JobSubmitResult insertJobIdempotent(Job job) {
            UUID existingId = byIdem.get(job.getIdempotencyKey());
            if (existingId != null) {
                return JobSubmitResult.alreadyExists(jobs.get(existingId));
            }
            byIdem.put(job.getIdempotencyKey(), job.getId());
            jobs.put(job.getId(), job);
            return JobSubmitResult.created(job);
        }

        @Override
        public synchronized Optional<Job> claimNextJob(String workerId, String queue, int visibilitySeconds) {
            return jobs.values().stream()
                    .filter(j -> j.getStatus() == JobStatus.PENDING && queue.equals(j.getQueue()))
                    .min(Comparator.comparingInt(Job::getPriority))
                    .map(j -> {
                        j.setStatus(JobStatus.RUNNING);
                        j.setWorkerId(workerId);
                        j.setAttemptCount(j.getAttemptCount() + 1);
                        j.setLeaseVersion(j.getLeaseVersion() + 1);
                        return j;
                    });
        }

        @Override
        public synchronized boolean extendLock(UUID jobId, String workerId, long leaseVersion, int visibilitySeconds) {
            Job j = jobs.get(jobId);
            return j != null
                    && j.getStatus() == JobStatus.RUNNING
                    && workerId.equals(j.getWorkerId())
                    && j.getLeaseVersion() == leaseVersion;
        }

        @Override
        public synchronized Optional<Job> findById(UUID jobId) {
            return Optional.ofNullable(jobs.get(jobId));
        }

        @Override
        public synchronized Optional<Job> completeJob(UUID jobId, String workerId, long leaseVersion) {
            Job j = jobs.get(jobId);
            if (j == null || j.getStatus() != JobStatus.RUNNING
                    || !workerId.equals(j.getWorkerId()) || j.getLeaseVersion() != leaseVersion) {
                return Optional.empty();
            }
            j.setStatus(JobStatus.COMPLETED);
            return Optional.of(j);
        }

        @Override
        public synchronized Optional<JobStatus> failJob(UUID jobId, String workerId, long leaseVersion, String error) {
            Job j = jobs.get(jobId);
            if (j == null || j.getStatus() != JobStatus.RUNNING
                    || !workerId.equals(j.getWorkerId()) || j.getLeaseVersion() != leaseVersion) {
                return Optional.empty();
            }
            j.setStatus(JobStatus.PENDING);
            j.setWorkerId(null);
            return Optional.of(JobStatus.PENDING);
        }

        @Override
        public synchronized boolean retryDLQJob(UUID jobId) {
            Job j = jobs.get(jobId);
            if (j == null || j.getStatus() != JobStatus.DLQ) {
                return false;
            }
            j.setStatus(JobStatus.PENDING);
            j.setAttemptCount(0);
            j.setWorkerId(null);
            return true;
        }

        @Override
        public synchronized int purgeDLQJobs() {
            List<UUID> toRemove = jobs.values().stream()
                    .filter(j -> j.getStatus() == JobStatus.DLQ)
                    .map(Job::getId)
                    .toList();
            toRemove.forEach(jobs::remove);
            return toRemove.size();
        }

        @Override
        public synchronized List<Map<String, Object>> getQueueStats() {
            return jobs.values().stream()
                    .collect(Collectors.groupingBy(Job::getQueue))
                    .entrySet().stream()
                    .map(e -> Map.<String, Object>of(
                            "queue", e.getKey(),
                            "pending_count", e.getValue().stream().filter(j -> j.getStatus() == JobStatus.PENDING).count(),
                            "running_count", e.getValue().stream().filter(j -> j.getStatus() == JobStatus.RUNNING).count(),
                            "completed_count", e.getValue().stream().filter(j -> j.getStatus() == JobStatus.COMPLETED).count(),
                            "dlq_count", e.getValue().stream().filter(j -> j.getStatus() == JobStatus.DLQ).count(),
                            "failed_count", e.getValue().stream().filter(j -> j.getStatus() == JobStatus.DLQ).count()
                    ))
                    .toList();
        }

        @Override
        public synchronized List<Job> findAllJobs(int limit) {
            return List.copyOf(jobs.values());
        }
    }
}
