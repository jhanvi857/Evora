package com.evora.benchmark;

import com.evora.api.http.HttpServer;
import com.evora.api.http.ServerSecurityConfig;
import com.evora.client.EvoraClient;
import com.evora.client.EvoraWorker;
import com.evora.client.JobRequest;
import com.evora.client.JobResult;
import com.evora.config.PostgresDataSourceFactory;
import com.evora.handler.SubmitJobCommandHandler;
import com.evora.lifecycle.JobLifecycleManager;
import com.evora.store.PostgresJobStore;
import com.evora.worker.PriorityWorkerDispatcher;
import com.zaxxer.hikari.HikariDataSource;

import java.net.ServerSocket;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Throughput benchmark measuring jobs/sec with 1, 4, and 16 worker threads
 * against a Postgres-backed Evora HttpServer.
 *
 * Usage:
 *   mvn test-compile exec:java -Dexec.mainClass=com.evora.benchmark.EvoraBenchmark
 *   (or set EVORA_POSTGRES_JDBC_URL, EVORA_POSTGRES_USERNAME, EVORA_POSTGRES_PASSWORD)
 */
public class EvoraBenchmark {
    private static final int JOBS_PER_RUN = 200;

    public static void main(String[] args) throws Exception {
        String jdbcUrl = System.getenv().getOrDefault("EVORA_POSTGRES_JDBC_URL", "jdbc:postgresql://localhost:5432/evora");
        String user = System.getenv().getOrDefault("EVORA_POSTGRES_USERNAME", "evora");
        String pass = System.getenv().getOrDefault("EVORA_POSTGRES_PASSWORD", "evora");

        HikariDataSource ds = PostgresDataSourceFactory.create(jdbcUrl, user, pass, 32);
        PostgresJobStore.initializeSchema(ds);
        PostgresJobStore store = new PostgresJobStore(ds);

        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }

        String apiKey = "bench-key";
        HttpServer server = new HttpServer(
                port,
                new SubmitJobCommandHandler(store),
                new PriorityWorkerDispatcher(store),
                store,
                new JobLifecycleManager(store),
                new ServerSecurityConfig(apiKey, apiKey, false, "*", 100_000)
        );
        Thread serverThread = new Thread(server::start, "bench-server");
        serverThread.setDaemon(true);
        serverThread.start();
        Thread.sleep(500);

        EvoraClient client = EvoraClient.create("http://localhost:" + port, apiKey);

        try {
            for (int workers : new int[]{1, 4, 16}) {
                String queue = "bench-" + workers + "-" + UUID.randomUUID().toString().substring(0, 6);
                for (int i = 0; i < JOBS_PER_RUN; i++) {
                    client.enqueue(JobRequest.builder()
                            .queue(queue)
                            .priority(1)
                            .idempotencyKey(queue + "-" + i)
                            .payload("{\"i\":" + i + "}")
                            .build());
                }

                CountDownLatch done = new CountDownLatch(JOBS_PER_RUN);
                EvoraWorker worker = EvoraWorker.builder()
                        .client(client)
                        .workerId("bench-worker-" + workers)
                        .queue(queue)
                        .concurrency(workers)
                        .pollIntervalMs(100)
                        .handler(job -> {
                            done.countDown();
                            return JobResult.success();
                        })
                        .build();

                long startNs = System.nanoTime();
                worker.start();
                boolean finished = done.await(60, TimeUnit.SECONDS);
                long elapsedNs = System.nanoTime() - startNs;
                worker.stop();

                double seconds = elapsedNs / 1_000_000_000.0;
                double jobsPerSec = JOBS_PER_RUN / seconds;
                System.out.printf("Workers=%2d | Completed=%d/%d | Time=%.2fs | Throughput=%.2f jobs/sec%n",
                        workers, finished ? JOBS_PER_RUN : (JOBS_PER_RUN - done.getCount()),
                        JOBS_PER_RUN, seconds, jobsPerSec);
            }
        } finally {
            server.stop();
            ds.close();
        }
    }
}
