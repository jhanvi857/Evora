package com.evora;

import com.evora.api.http.HttpServer;
import com.evora.api.http.ServerSecurityConfig;
import com.evora.config.PostgresDataSourceFactory;
import com.evora.handler.SubmitJobCommandHandler;
import com.evora.lifecycle.JobLifecycleManager;
import com.evora.store.PostgresJobStore;
import com.evora.worker.PriorityWorkerDispatcher;
import com.evora.worker.VisibilityTimeoutSweeper;
import com.zaxxer.hikari.HikariDataSource;
import io.github.cdimascio.dotenv.Dotenv;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class EvoraApplication {
    private static final Logger log = LoggerFactory.getLogger(EvoraApplication.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    public static void main(String[] args) {
        Dotenv dotenv = Dotenv.configure()
                .ignoreIfMissing()
                .ignoreIfMalformed()
                .load();

        String jdbcUrl = env(dotenv, "EVORA_POSTGRES_JDBC_URL", "jdbc:postgresql://localhost:5432/evora");
        String pgUser = env(dotenv, "EVORA_POSTGRES_USERNAME", "evora");
        String pgPass = env(dotenv, "EVORA_POSTGRES_PASSWORD", "evora");
        int poolSize = Integer.parseInt(env(dotenv, "EVORA_POSTGRES_POOL_SIZE", "10"));

        int serverPort = Integer.parseInt(env(dotenv, "EVORA_SERVER_PORT", "8080"));

        String apiKey = env(dotenv, "EVORA_API_KEY", "");
        if (apiKey.isBlank()) {
            apiKey = generateEphemeralKey();
            log.warn("[Evora] EVORA_API_KEY not set. Generated ephemeral API key for this session: {}", apiKey);
        }
        String adminKey = env(dotenv, "EVORA_ADMIN_KEY", "");
        boolean allowInsecureAdmin = Boolean.parseBoolean(env(dotenv, "EVORA_ALLOW_INSECURE_ADMIN", "false"));
        if (adminKey.isBlank() && !allowInsecureAdmin) {
            adminKey = generateEphemeralKey();
            log.warn("[Evora] EVORA_ADMIN_KEY not set. Generated ephemeral Admin key for this session: {}", adminKey);
        }

        ServerSecurityConfig securityConfig = new ServerSecurityConfig(
                apiKey,
                adminKey,
                allowInsecureAdmin,
                env(dotenv, "EVORA_CORS_ORIGIN", "http://localhost:" + serverPort),
                Integer.parseInt(env(dotenv, "EVORA_RATE_LIMIT_PER_SEC", "500"))
        );

        HikariDataSource dataSource = PostgresDataSourceFactory.create(jdbcUrl, pgUser, pgPass, poolSize);
        PostgresJobStore.initializeSchema(dataSource);

        PostgresJobStore jobStore = new PostgresJobStore(dataSource);
        SubmitJobCommandHandler submitHandler = new SubmitJobCommandHandler(jobStore);
        PriorityWorkerDispatcher dispatcher = new PriorityWorkerDispatcher(jobStore);
        JobLifecycleManager lifecycleManager = new JobLifecycleManager(jobStore);

        ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "evora-visibility-sweeper");
            t.setDaemon(true);
            return t;
        });
        sweeper.scheduleAtFixedRate(new VisibilityTimeoutSweeper(jobStore), 10, 10, TimeUnit.SECONDS);

        HttpServer server = new HttpServer(
                serverPort, submitHandler, dispatcher, jobStore, lifecycleManager, securityConfig);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("[Evora] Shutting down...");
            server.stop();
            sweeper.shutdown();
            dataSource.close();
        }, "evora-shutdown"));

        server.start();
    }

    private static String generateEphemeralKey() {
        byte[] bytes = new byte[24];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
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
