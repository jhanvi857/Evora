package com.evora.store;

import com.evora.api.http.HttpServer;
import com.evora.api.http.ServerSecurityConfig;
import com.evora.client.EvoraClient;
import com.evora.client.JobRequest;
import com.evora.command.SubmitJobCommand;
import com.evora.config.PostgresDataSourceFactory;
import com.evora.domain.Job;
import com.evora.domain.JobStatus;
import com.evora.handler.SubmitJobCommandHandler;
import com.evora.lifecycle.JobLifecycleManager;
import com.evora.worker.PriorityWorkerDispatcher;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers(disabledWithoutDocker = true)
public class PostgresConcurrencyTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("evora")
            .withUsername("evora")
            .withPassword("evora");

    private static HikariDataSource dataSource;
    private static PostgresJobStore jobStore;

    @BeforeAll
    static void setupDb() {
        dataSource = PostgresDataSourceFactory.create(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 10);
        PostgresJobStore.initializeSchema(dataSource);
        jobStore = new PostgresJobStore(dataSource);
    }

    @AfterAll
    static void teardownDb() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @BeforeEach
    void cleanTables() {
        jobStore.truncateAllData();
    }

    @Test
    void twoThreadsCompetingForSameJobOnlyOneClaimsIt() throws Exception {
        SubmitJobCommand cmd = new SubmitJobCommand(
                UUID.randomUUID().toString(),
                "test",
                "critical",
                "1",
                "{\"task\":\"race\"}",
                "race-" + UUID.randomUUID(),
                Instant.now()
        );
        Job inserted = jobStore.insertJobIdempotent(new Job(cmd)).getJob();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Optional<Job>> results = Collections.synchronizedList(new ArrayList<>());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = pool.submit(() -> {
                ready.countDown();
                startGate.await();
                results.add(jobStore.claimNextJob("worker-1", "critical", 30));
                return null;
            });
            Future<?> f2 = pool.submit(() -> {
                ready.countDown();
                startGate.await();
                results.add(jobStore.claimNextJob("worker-2", "critical", 30));
                return null;
            });

            ready.await();
            startGate.countDown();
            f1.get();
            f2.get();
        } finally {
            pool.shutdownNow();
        }

        long winners = results.stream().filter(Optional::isPresent).count();
        assertEquals(1, winners, "FOR UPDATE SKIP LOCKED must allow exactly one worker to claim the job");
        Job winner = results.stream().filter(Optional::isPresent).map(Optional::get).findFirst().orElseThrow();
        assertEquals(inserted.getId(), winner.getId());
    }

    @Test
    void staleWorkerGets409OnCompleteAndFailAfterLeaseEviction() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        String apiKey = "test-concurrency-key";
        HttpServer server = new HttpServer(
                port,
                new SubmitJobCommandHandler(jobStore),
                new PriorityWorkerDispatcher(jobStore),
                jobStore,
                new JobLifecycleManager(jobStore),
                new ServerSecurityConfig(apiKey, apiKey, false, "http://localhost:" + port, 500)
        );
        Thread serverThread = new Thread(server::start, "tc-http-server");
        serverThread.setDaemon(true);
        serverThread.start();

        HttpClient rawHttp = HttpClient.newHttpClient();
        waitForHealth(rawHttp, port);

        try {
            EvoraClient client = EvoraClient.create("http://localhost:" + port, apiKey);
            Job created = client.enqueue(JobRequest.builder()
                    .queue("critical")
                    .priority(1)
                    .idempotencyKey("evict-" + UUID.randomUUID())
                    .payload("{\"order\":42}")
                    .build());

            // 1. worker-1 claims the job
            Job w1Claim = client.pollNextJob("worker-1", "critical").orElseThrow();
            assertEquals(created.getId(), w1Claim.getId());

            // 2. Simulate lease expiry and sweeper requeue
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE jobs SET locked_until = NOW() - INTERVAL '5 seconds' WHERE id = ?")) {
                ps.setObject(1, created.getId());
                ps.executeUpdate();
            }
            assertEquals(1, jobStore.sweepExpiredLocks(10));

            // 3. worker-2 claims the requeued job
            Job w2Claim = client.pollNextJob("worker-2", "critical").orElseThrow();
            assertEquals(created.getId(), w2Claim.getId());
            assertEquals(2, w2Claim.getAttemptCount());

            // 4. Stale worker-1 attempts /complete and /fail -> rejected with JOB_EVICTED (400; NioFlow lacks 409)
            HttpResponse<String> staleComplete = rawHttp.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/jobs/" + created.getId() + "/complete"))
                            .header("Content-Type", "application/json")
                            .header("X-API-Key", apiKey)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"worker_id\":\"worker-1\",\"lease_version\":1}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, staleComplete.statusCode());
            assertTrue(staleComplete.body().contains("JOB_EVICTED"));

            HttpResponse<String> staleFail = rawHttp.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/jobs/" + created.getId() + "/fail"))
                            .header("Content-Type", "application/json")
                            .header("X-API-Key", apiKey)
                            .POST(HttpRequest.BodyPublishers.ofString("{\"worker_id\":\"worker-1\",\"lease_version\":1,\"error\":\"late\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, staleFail.statusCode());
            assertTrue(staleFail.body().contains("JOB_EVICTED"));

            // 5. Active worker-2 completes successfully -> 200 OK
            assertTrue(client.complete(created.getId().toString(), "worker-2", w2Claim.getLeaseVersion()));
            Job finalJob = jobStore.findById(created.getId()).orElseThrow();
            assertEquals(JobStatus.COMPLETED, finalJob.getStatus());
            assertEquals("worker-2", finalJob.getWorkerId());
        } finally {
            server.stop();
        }
    }

    private static void waitForHealth(HttpClient http, int port) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<String> res = http.send(
                        HttpRequest.newBuilder().uri(URI.create("http://localhost:" + port + "/health")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
                Thread.sleep(50);
            }
        }
        fail("Server failed to start");
    }
}
