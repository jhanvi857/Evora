package com.evora.api.http;

import com.evora.bus.InMemoryEventBus;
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

import static org.junit.jupiter.api.Assertions.*;

public class HttpOrderServerIntegrationTest {
    private static final String API_KEY = "test-api-key";
    private static final String ADMIN_KEY = "test-admin-key";

    private static HttpOrderServer server;
    private static int port;
    private static InMemoryJobStore fakeStore;
    private static HttpClient rawHttp;

    @BeforeAll
    static void startServer() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        fakeStore = new InMemoryJobStore();
        InMemoryEventBus bus = new InMemoryEventBus();
        SubmitJobCommandHandler submitHandler = new SubmitJobCommandHandler(fakeStore, bus);
        PriorityWorkerDispatcher dispatcher = new PriorityWorkerDispatcher(fakeStore);
        JobLifecycleManager lifecycle = new JobLifecycleManager(fakeStore, bus);
        ServerSecurityConfig security = new ServerSecurityConfig(API_KEY, ADMIN_KEY, false, "http://localhost:" + port, 200);

        server = new HttpOrderServer(port, submitHandler, dispatcher, fakeStore, lifecycle, null, "evora", security);
        Thread t = new Thread(server::start, "test-http-server");
        t.setDaemon(true);
        t.start();

        rawHttp = HttpClient.newHttpClient();
        // Wait until /health responds 200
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

        // Wrong worker attempting to complete or fail must be rejected (409 -> false)
        assertFalse(client.complete(created.getId().toString(), "worker-B"));
        assertFalse(client.fail(created.getId().toString(), "worker-B", "err"));

        // Correct worker completes
        assertTrue(client.complete(created.getId().toString(), "worker-A"));
        assertFalse(client.complete(created.getId().toString(), "worker-A"), "Already completed job cannot be completed again");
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
                        return j;
                    });
        }

        @Override
        public synchronized Optional<Job> findById(UUID jobId) {
            return Optional.ofNullable(jobs.get(jobId));
        }

        @Override
        public synchronized Optional<Job> completeJob(UUID jobId, String workerId) {
            Job j = jobs.get(jobId);
            if (j == null || j.getStatus() != JobStatus.RUNNING || !workerId.equals(j.getWorkerId())) {
                return Optional.empty();
            }
            j.setStatus(JobStatus.COMPLETED);
            return Optional.of(j);
        }

        @Override
        public synchronized Optional<JobStatus> failJob(UUID jobId, String workerId, String error) {
            Job j = jobs.get(jobId);
            if (j == null || j.getStatus() != JobStatus.RUNNING || !workerId.equals(j.getWorkerId())) {
                return Optional.empty();
            }
            j.setStatus(JobStatus.PENDING);
            j.setWorkerId(null);
            return Optional.of(JobStatus.PENDING);
        }

        @Override
        public synchronized List<Job> findAllJobs(int limit) {
            return List.copyOf(jobs.values());
        }
    }
}
