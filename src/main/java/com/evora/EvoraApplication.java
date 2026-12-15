package com.evora;

import com.evora.api.http.HttpOrderServer;
import com.evora.api.http.ServerSecurityConfig;
import com.evora.bus.InMemoryEventBus;
import com.evora.config.PostgresDataSourceFactory;
import com.evora.handler.SubmitJobCommandHandler;
import com.evora.lifecycle.JobLifecycleManager;
import com.evora.outbox.OutboxRelay;
import com.evora.projection.JobProjector;
import com.evora.store.PostgresJobStore;
import com.evora.worker.PriorityWorkerDispatcher;
import com.evora.worker.VisibilityTimeoutSweeper;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.zaxxer.hikari.HikariDataSource;
import io.github.cdimascio.dotenv.Dotenv;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class EvoraApplication {
    private static final Logger log = LoggerFactory.getLogger(EvoraApplication.class);

    public static void main(String[] args) {
        Dotenv dotenv = Dotenv.configure()
                .ignoreIfMissing()
                .ignoreIfMalformed()
                .load();

        String jdbcUrl = env(dotenv, "EVORA_POSTGRES_JDBC_URL", "jdbc:postgresql://localhost:5432/evora");
        String pgUser = env(dotenv, "EVORA_POSTGRES_USERNAME", "evora");
        String pgPass = env(dotenv, "EVORA_POSTGRES_PASSWORD", "evora");
        int poolSize = Integer.parseInt(env(dotenv, "EVORA_POSTGRES_POOL_SIZE", "10"));

        String mongoUri = env(dotenv, "EVORA_MONGO_URI", "mongodb://localhost:27017");
        String mongoDb = env(dotenv, "EVORA_MONGO_DATABASE", "evora");
        int serverPort = Integer.parseInt(env(dotenv, "EVORA_SERVER_PORT", "8080"));
        long outboxIntervalMs = Long.parseLong(env(dotenv, "EVORA_OUTBOX_POLL_INTERVAL_MS", "500"));

        ServerSecurityConfig securityConfig = new ServerSecurityConfig(
                env(dotenv, "EVORA_API_KEY", ""),
                env(dotenv, "EVORA_ADMIN_KEY", ""),
                Boolean.parseBoolean(env(dotenv, "EVORA_ALLOW_INSECURE_ADMIN", "false")),
                env(dotenv, "EVORA_CORS_ORIGIN", "http://localhost:" + serverPort),
                Integer.parseInt(env(dotenv, "EVORA_RATE_LIMIT_PER_SEC", "500"))
        );

        HikariDataSource dataSource = PostgresDataSourceFactory.create(jdbcUrl, pgUser, pgPass, poolSize);
        PostgresJobStore.initializeSchema(dataSource);

        MongoClient mongoClient = MongoClients.create(mongoUri);
        InMemoryEventBus eventBus = new InMemoryEventBus();
        PostgresJobStore jobStore = new PostgresJobStore(dataSource);
        JobProjector projector = new JobProjector(mongoClient, mongoDb);

        OutboxRelay outboxRelay = new OutboxRelay(dataSource, projector, outboxIntervalMs);
        outboxRelay.start();

        SubmitJobCommandHandler submitHandler = new SubmitJobCommandHandler(jobStore, eventBus);
        PriorityWorkerDispatcher dispatcher = new PriorityWorkerDispatcher(jobStore);
        JobLifecycleManager lifecycleManager = new JobLifecycleManager(jobStore, eventBus);

        ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "evora-visibility-sweeper");
            t.setDaemon(true);
            return t;
        });
        sweeper.scheduleAtFixedRate(new VisibilityTimeoutSweeper(jobStore), 10, 10, TimeUnit.SECONDS);

        HttpOrderServer server = new HttpOrderServer(
                serverPort, submitHandler, dispatcher, jobStore, lifecycleManager, mongoClient, mongoDb, securityConfig);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("[Evora] Shutting down...");
            server.stop();
            sweeper.shutdown();
            outboxRelay.close();
            mongoClient.close();
            dataSource.close();
        }, "evora-shutdown"));

        server.start();
    }

    private static String env(Dotenv dotenv, String key, String defaultValue) {
        String val = System.getenv(key);
        if (val != null && !val.isBlank()) {
            return val.trim();
        }
        val = dotenv.get(key);
        return (val != null && !val.isBlank()) ? val.trim() : defaultValue;
    }
}
