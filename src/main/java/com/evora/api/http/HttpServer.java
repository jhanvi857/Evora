package com.evora.api.http;

import com.evora.command.SubmitJobCommand;
import com.evora.domain.Job;
import com.evora.domain.JobStatus;
import com.evora.domain.JobSubmitResult;
import com.evora.handler.SubmitJobCommandHandler;
import com.evora.lifecycle.JobLifecycleManager;
import com.evora.store.PostgresJobStore;
import com.evora.worker.PriorityWorkerDispatcher;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.jhanvi857.nioflow.NioFlowApp;
import io.github.jhanvi857.nioflow.protocol.HttpResponse;
import io.github.jhanvi857.nioflow.protocol.HttpStatus;
import io.github.jhanvi857.nioflow.routing.HttpContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class HttpServer {
    private static final Logger log = LoggerFactory.getLogger(HttpServer.class);
    private static final int MAX_PAYLOAD_BYTES = 512 * 1024;
    private static final int MAX_RATE_BUCKETS = 10_000;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final int port;
    private final ObjectMapper objectMapper;
    private final SubmitJobCommandHandler submitHandler;
    private final PriorityWorkerDispatcher dispatcher;
    private final PostgresJobStore jobStore;
    private final JobLifecycleManager lifecycleManager;
    private final ServerSecurityConfig securityConfig;
    private final Map<String, TokenBucket> rateBuckets = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, TokenBucket> eldest) {
                    return size() > MAX_RATE_BUCKETS;
                }
            });
    private volatile NioFlowApp app;

    public HttpServer(
            int port,
            SubmitJobCommandHandler submitHandler,
            PriorityWorkerDispatcher dispatcher,
            PostgresJobStore jobStore,
            JobLifecycleManager lifecycleManager) {
        this(port, submitHandler, dispatcher, jobStore, lifecycleManager, ServerSecurityConfig.insecureDevDefaults());
    }

    public HttpServer(
            int port,
            SubmitJobCommandHandler submitHandler,
            PriorityWorkerDispatcher dispatcher,
            PostgresJobStore jobStore,
            JobLifecycleManager lifecycleManager,
            ServerSecurityConfig securityConfig) {
        this.port = port;
        this.submitHandler = submitHandler;
        this.dispatcher = dispatcher;
        this.jobStore = jobStore;
        this.lifecycleManager = lifecycleManager;
        this.securityConfig = securityConfig != null ? securityConfig : ServerSecurityConfig.insecureDevDefaults();
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public void start() {
        NioFlowApp flowApp = new NioFlowApp();
        this.app = flowApp;

        flowApp.use((ctx, next) -> {
            applySecurityHeaders(ctx);
            if ("OPTIONS".equalsIgnoreCase(ctx.method())) {
                ctx.status(204).send("");
                return;
            }
            if (!checkRateLimit(ctx)) {
                ctx.status(429).json(Map.of("error", "RATE_LIMITED", "message", "Too many requests"));
                return;
            }
            if (!checkAuth(ctx)) {
                return;
            }
            String cleanPath = stripQuery(ctx.path());
            if ("GET".equalsIgnoreCase(ctx.method())
                    && ("/jobs/poll".equals(cleanPath) || "/api/v1/jobs/poll".equals(cleanPath))) {
                handlePollJob(ctx);
                return;
            }
            next.handle(ctx);
        });

        flowApp.onError((ex, ctx) -> {
            log.error("Unhandled error processing {} {}", ctx.method(), ctx.path(), ex);
            ctx.status(500).json(Map.of("error", "INTERNAL_ERROR", "message", "An unexpected error occurred"));
        });

        // Health
        flowApp.get("/health", this::handleHealth);
        flowApp.get("/api/v1/health", this::handleHealth);

        // Job creation
        flowApp.post("/jobs", this::handleCreateJob);
        flowApp.post("/api/v1/jobs", this::handleCreateJob);

        // Polling & listing
        flowApp.get("/jobs/poll", this::handlePollJob);
        flowApp.get("/api/v1/jobs/poll", this::handlePollJob);
        flowApp.get("/jobs/dlq", this::handleListDlq);
        flowApp.get("/api/v1/jobs/dlq", this::handleListDlq);
        flowApp.get("/system/jobs", this::handleListJobs);
        flowApp.get("/api/v1/jobs", this::handleListJobs);

        // DLQ & Admin
        flowApp.post("/jobs/dlq/retry-all", this::handleRetryAllDlq);
        flowApp.post("/api/v1/jobs/dlq/retry-all", this::handleRetryAllDlq);
        flowApp.post("/jobs/dlq/purge", this::handlePurgeDlq);
        flowApp.post("/api/v1/jobs/dlq/purge", this::handlePurgeDlq);
        flowApp.post("/admin/reset", this::handleAdminReset);

        // Stats
        flowApp.get("/queues/stats", this::handleQueueStats);
        flowApp.get("/api/v1/queues/stats", this::handleQueueStats);

        // Parameterized job endpoints
        flowApp.post("/jobs/:id/heartbeat", this::handleHeartbeat);
        flowApp.post("/api/v1/jobs/:id/heartbeat", this::handleHeartbeat);
        flowApp.post("/jobs/:id/complete", this::handleComplete);
        flowApp.post("/api/v1/jobs/:id/complete", this::handleComplete);
        flowApp.post("/jobs/:id/fail", this::handleFail);
        flowApp.post("/api/v1/jobs/:id/fail", this::handleFail);
        flowApp.post("/jobs/:id/cancel", this::handleCancel);
        flowApp.post("/api/v1/jobs/:id/cancel", this::handleCancel);
        flowApp.post("/jobs/:id/retry", this::handleRetry);
        flowApp.post("/api/v1/jobs/:id/retry", this::handleRetry);
        flowApp.get("/jobs/:id/events", this::handleGetEvents);
        flowApp.get("/api/v1/jobs/:id/events", this::handleGetEvents);
        flowApp.get("/jobs/:id", this::handleGetJob);
        flowApp.get("/api/v1/jobs/:id", this::handleGetJob);

        // Classpath static UI assets (works inside or outside repo directory)
        flowApp.get("/", ctx -> serveStaticAsset(ctx, "index.html"));
        flowApp.get("/index.html", ctx -> serveStaticAsset(ctx, "index.html"));
        flowApp.get("/admin.html", ctx -> serveStaticAsset(ctx, "admin.html"));
        flowApp.get("/script.js", ctx -> serveStaticAsset(ctx, "script.js"));
        flowApp.get("/admin-script.js", ctx -> serveStaticAsset(ctx, "admin-script.js"));
        flowApp.get("/style.css", ctx -> serveStaticAsset(ctx, "style.css"));

        log.info("[NioFlow] Evora Job Queue Control Plane listening on port {}", port);
        flowApp.listen(port);
    }

    public void stop() {
        NioFlowApp current = this.app;
        if (current != null) {
            current.drainAndStop(5, TimeUnit.SECONDS);
        }
    }

    private void serveStaticAsset(HttpContext ctx, String assetName) {
        if (assetName.contains("..") || assetName.contains("/") || assetName.contains("\\")) {
            ctx.status(400).json(Map.of("error", "INVALID_ASSET"));
            return;
        }
        String resourcePath = "static/" + assetName;
        try (InputStream is = HttpServer.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (is == null) {
                ctx.status(404).json(Map.of("error", "NOT_FOUND"));
                return;
            }
            byte[] bytes = is.readAllBytes();
            HttpResponse response = new HttpResponse(HttpStatus.OK, bytes);
            response.setContentType(contentTypeFor(assetName));
            ctx.setResponse(response);
        } catch (IOException e) {
            log.error("Failed to read static asset {}", resourcePath, e);
            ctx.status(500).json(Map.of("error", "INTERNAL_ERROR"));
        }
    }

    private static String contentTypeFor(String assetName) {
        if (assetName.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (assetName.endsWith(".js")) {
            return "application/javascript; charset=utf-8";
        }
        if (assetName.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        return "application/octet-stream";
    }

    private void handleHealth(HttpContext ctx) {
        ctx.status(200).json(Map.of(
                "status", "UP",
                "service", "Evora Distributed Job Queue Engine",
                "version", "1.0.0",
                "timestamp", Instant.now().toString()
        ));
    }

    private void handleCreateJob(HttpContext ctx) {
        try {
            String contentLengthHeader = ctx.header("Content-Length");
            if (contentLengthHeader != null) {
                try {
                    if (Long.parseLong(contentLengthHeader.trim()) > MAX_PAYLOAD_BYTES) {
                        ctx.status(400).json(Map.of("error", "PAYLOAD_TOO_LARGE", "message", "Payload exceeds 512KB limit."));
                        return;
                    }
                } catch (NumberFormatException ignored) {
                }
            }

            String bodyString = ctx.bodyAsString();
            if (bodyString == null || bodyString.isBlank()) {
                ctx.status(400).json(Map.of("error", "INVALID_REQUEST", "message", "Request body is required"));
                return;
            }
            if (bodyString.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
                ctx.status(400).json(Map.of("error", "PAYLOAD_TOO_LARGE", "message", "Payload exceeds 512KB limit."));
                return;
            }

            Map<String, Object> bodyMap = objectMapper.readValue(bodyString, MAP_TYPE);
            String idempotencyKey = nonBlankOrDefault(bodyMap.get("idempotencyKey"), UUID.randomUUID().toString());
            String queue = nonBlankOrDefault(bodyMap.get("queue"), "default");
            String priority = bodyMap.get("priority") != null ? String.valueOf(bodyMap.get("priority")) : "5";
            String payloadJson = normalizePayloadJson(bodyMap.get("payload"));

            SubmitJobCommand cmd = new SubmitJobCommand(
                    UUID.randomUUID().toString(),
                    "api",
                    queue,
                    priority,
                    payloadJson,
                    idempotencyKey,
                    Instant.now()
            );

            JobSubmitResult result = submitHandler.handle(cmd);
            if (result.isAlreadyExists()) {
                ctx.status(200).json(Map.of("already_exists", true, "job", result.getJob()));
            } else {
                ctx.status(201).json(result.getJob());
            }
        } catch (IllegalArgumentException | JsonProcessingException e) {
            ctx.status(400).json(Map.of("error", "INVALID_REQUEST", "message", "Malformed job request or invalid JSON payload"));
        } catch (Exception e) {
            log.error("Failed to create job", e);
            ctx.status(500).json(Map.of("error", "INTERNAL_ERROR", "message", "Failed to submit job"));
        }
    }

    private void handlePollJob(HttpContext ctx) {
        String workerId = queryParam(ctx, "worker_id");
        if (workerId == null || workerId.isBlank()) {
            ctx.status(400).json(Map.of("error", "INVALID_REQUEST", "message", "worker_id required"));
            return;
        }
        String queue = queryParam(ctx, "queue");
        Optional<Job> job = dispatcher.pollNextJob(workerId.trim(), queue);
        if (job.isPresent()) {
            ctx.json(job.get());
        } else {
            ctx.status(404).json(Map.of("message", "No jobs available"));
        }
    }

    private void handleListDlq(HttpContext ctx) {
        ctx.json(jobStore.findDLQJobs(50, 0));
    }

    private void handleListJobs(HttpContext ctx) {
        ctx.json(jobStore.findAllJobs(100));
    }

    private void handleRetryAllDlq(HttpContext ctx) {
        int count = jobStore.retryAllDLQJobs();
        ctx.status(200).json(Map.of("status", "retried_all", "count", count));
    }

    private void handlePurgeDlq(HttpContext ctx) {
        int count = jobStore.purgeDLQJobs();
        ctx.status(200).json(Map.of("status", "purged", "count", count));
    }

    private void handleAdminReset(HttpContext ctx) {
        try {
            jobStore.truncateAllData();
            ctx.status(200).json(Map.of("status", "reset_successful", "message", "All database tables purged."));
        } catch (Exception e) {
            log.error("Admin reset failed", e);
            ctx.status(500).json(Map.of("error", "INTERNAL_ERROR", "message", "Reset failed"));
        }
    }

    private void handleQueueStats(HttpContext ctx) {
        ctx.json(jobStore.getQueueStats());
    }

    private void handleHeartbeat(HttpContext ctx) {
        UUID jobId = parseUuidOr400(ctx);
        if (jobId == null) {
            return;
        }
        try {
            Map<String, Object> body = readJsonMap(ctx.bodyAsString());
            String workerId = requireNonBlankString(body.get("worker_id"), "worker_id");
            long leaseVersion = requirePositiveLong(body.get("lease_version"), "lease_version");
            boolean extended = jobStore.extendLock(jobId, workerId, leaseVersion, 30);
            if (!extended) {
                ctx.status(400).json(Map.of("error", "JOB_EVICTED", "message", "Worker lease expired, lease fenced, or job not running."));
            } else {
                ctx.status(200).json(Map.of("status", "ok"));
            }
        } catch (IllegalArgumentException | JsonProcessingException e) {
            ctx.status(400).json(Map.of("error", "INVALID_REQUEST", "message", "Invalid heartbeat payload"));
        }
    }

    private void handleComplete(HttpContext ctx) {
        UUID jobId = parseUuidOr400(ctx);
        if (jobId == null) {
            return;
        }
        try {
            Map<String, Object> body = readJsonMap(ctx.bodyAsString());
            String workerId = requireNonBlankString(body.get("worker_id"), "worker_id");
            long leaseVersion = requirePositiveLong(body.get("lease_version"), "lease_version");
            boolean completed = lifecycleManager.complete(jobId, workerId, leaseVersion);
            if (!completed) {
                ctx.status(400).json(Map.of("error", "JOB_EVICTED", "message", "Job is not running on this worker/lease."));
                return;
            }
            ctx.status(200).json(Map.of("status", "completed"));
        } catch (IllegalArgumentException | JsonProcessingException e) {
            ctx.status(400).json(Map.of("error", "INVALID_REQUEST", "message", "Invalid complete payload"));
        }
    }

    private void handleFail(HttpContext ctx) {
        UUID jobId = parseUuidOr400(ctx);
        if (jobId == null) {
            return;
        }
        try {
            Map<String, Object> body = readJsonMap(ctx.bodyAsString());
            String workerId = requireNonBlankString(body.get("worker_id"), "worker_id");
            long leaseVersion = requirePositiveLong(body.get("lease_version"), "lease_version");
            String error = nonBlankOrDefault(body.get("error"), "Unknown error");
            Optional<JobStatus> outcome = lifecycleManager.fail(jobId, workerId, leaseVersion, error);
            if (outcome.isEmpty()) {
                ctx.status(400).json(Map.of("error", "JOB_EVICTED", "message", "Job is not running on this worker/lease."));
                return;
            }
            ctx.status(200).json(Map.of("status", "failed", "next_status", outcome.get().name()));
        } catch (IllegalArgumentException | JsonProcessingException e) {
            ctx.status(400).json(Map.of("error", "INVALID_REQUEST", "message", "Invalid fail payload"));
        }
    }

    private void handleCancel(HttpContext ctx) {
        UUID jobId = parseUuidOr400(ctx);
        if (jobId == null) {
            return;
        }
        try {
            String bodyAsString = ctx.bodyAsString();
            String reason = "Cancelled by user";
            if (bodyAsString != null && !bodyAsString.isBlank()) {
                Map<String, Object> body = readJsonMap(bodyAsString);
                reason = nonBlankOrDefault(body.get("reason"), reason);
            }
            boolean cancelled = lifecycleManager.cancel(jobId, reason);
            if (!cancelled) {
                ctx.status(400).json(Map.of("error", "CANNOT_CANCEL", "message", "Job not found or already terminal."));
                return;
            }
            ctx.status(200).json(Map.of("status", "cancelled"));
        } catch (JsonProcessingException e) {
            ctx.status(400).json(Map.of("error", "INVALID_REQUEST", "message", "Invalid cancel payload"));
        }
    }

    private void handleRetry(HttpContext ctx) {
        UUID jobId = parseUuidOr400(ctx);
        if (jobId == null) {
            return;
        }
        boolean retried = jobStore.retryDLQJob(jobId);
        if (!retried) {
            ctx.status(400).json(Map.of("error", "NOT_IN_DLQ", "message", "Job not found or not in DLQ."));
            return;
        }
        ctx.status(200).json(Map.of("status", "retried"));
    }

    private void handleGetEvents(HttpContext ctx) {
        UUID jobId = parseUuidOr400(ctx);
        if (jobId == null) {
            return;
        }
        ctx.json(jobStore.findEventsByJobId(jobId));
    }

    private void handleGetJob(HttpContext ctx) {
        UUID jobId = parseUuidOr400(ctx);
        if (jobId == null) {
            return;
        }
        jobStore.findById(jobId)
                .ifPresentOrElse(ctx::json, () -> ctx.status(404).json(Map.of("error", "NOT_FOUND")));
    }

    private UUID parseUuidOr400(HttpContext ctx) {
        try {
            return UUID.fromString(ctx.pathParam("id"));
        } catch (Exception e) {
            ctx.status(400).json(Map.of("error", "INVALID_JOB_ID", "message", "Job ID must be a valid UUID"));
            return null;
        }
    }

    private String normalizePayloadJson(Object rawPayload) throws JsonProcessingException {
        if (rawPayload == null) {
            return "{}";
        }
        if (rawPayload instanceof String str) {
            if (str.isBlank()) {
                return "{}";
            }
            objectMapper.readTree(str);
            return str;
        }
        return objectMapper.writeValueAsString(rawPayload);
    }

    private Map<String, Object> readJsonMap(String body) throws JsonProcessingException {
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("Empty JSON body");
        }
        return objectMapper.readValue(body, MAP_TYPE);
    }

    private static String nonBlankOrDefault(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? fallback : s;
    }

    private static String requireNonBlankString(Object value, String field) {
        if (value == null || String.valueOf(value).isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return String.valueOf(value).trim();
    }

    private static long requirePositiveLong(Object value, String field) {
        if (value instanceof Number num) {
            long v = num.longValue();
            if (v > 0) {
                return v;
            }
        } else if (value instanceof String s && !s.isBlank()) {
            try {
                long v = Long.parseLong(s.trim());
                if (v > 0) {
                    return v;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        throw new IllegalArgumentException(field + " must be a positive integer");
    }

    private void applySecurityHeaders(HttpContext ctx) {
        if (securityConfig.corsOrigin() != null && !securityConfig.corsOrigin().isBlank()) {
            ctx.header("Access-Control-Allow-Origin", securityConfig.corsOrigin());
            ctx.header("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            ctx.header("Access-Control-Allow-Headers", "Content-Type, Authorization, X-API-Key");
        }
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("X-Frame-Options", "DENY");
    }

    private boolean checkAuth(HttpContext ctx) {
        String path = stripQuery(ctx.path());
        if ("/health".equals(path) || "/api/v1/health".equals(path)) {
            return true;
        }
        if (!path.startsWith("/jobs") && !path.startsWith("/api/v1/") && !path.startsWith("/system/")
                && !path.startsWith("/queues/") && !path.startsWith("/admin/")) {
            return true; // Static UI assets
        }

        String token = extractToken(ctx);
        boolean isAdminRoute = path.startsWith("/admin/")
                || path.equals("/jobs/dlq/purge")
                || path.equals("/api/v1/jobs/dlq/purge");

        if (isAdminRoute) {
            if (!securityConfig.matchesAdminKey(token)) {
                ctx.status(403).json(Map.of("error", "FORBIDDEN", "message", "Admin credentials required"));
                return false;
            }
            return true;
        }

        if (!securityConfig.matchesApiKey(token)) {
            ctx.status(401).json(Map.of("error", "UNAUTHORIZED", "message", "Valid API key required"));
            return false;
        }
        return true;
    }

    private static String stripQuery(String path) {
        if (path == null) {
            return "";
        }
        int q = path.indexOf('?');
        return q >= 0 ? path.substring(0, q) : path;
    }

    private static String queryParam(HttpContext ctx, String name) {
        String direct = ctx.query(name);
        if (direct != null) {
            return direct;
        }
        String path = ctx.path();
        if (path == null) {
            return null;
        }
        int q = path.indexOf('?');
        if (q < 0 || q == path.length() - 1) {
            return null;
        }
        String query = path.substring(q + 1);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                if (name.equals(k)) {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                }
            }
        }
        return null;
    }

    private static String extractToken(HttpContext ctx) {
        String apiKey = ctx.header("X-API-Key");
        if (apiKey != null && !apiKey.isBlank()) {
            return apiKey.trim();
        }
        String auth = ctx.header("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7).trim();
        }
        return null;
    }

    private boolean checkRateLimit(HttpContext ctx) {
        int limit = securityConfig.rateLimitPerSecond();
        if (limit <= 0) {
            return true;
        }
        String token = extractToken(ctx);
        String clientKey = (token != null && !token.isBlank()) ? "key:" + token : "anonymous";
        TokenBucket bucket;
        synchronized (rateBuckets) {
            bucket = rateBuckets.computeIfAbsent(clientKey, k -> new TokenBucket(limit));
        }
        return bucket.tryConsume();
    }

    private static final class TokenBucket {
        private final int capacity;
        private final AtomicLong tokens;
        private volatile long lastRefillSecond;

        TokenBucket(int perSecond) {
            this.capacity = Math.max(1, perSecond);
            this.tokens = new AtomicLong(this.capacity);
            this.lastRefillSecond = System.currentTimeMillis() / 1000L;
        }

        boolean tryConsume() {
            long nowSecond = System.currentTimeMillis() / 1000L;
            if (nowSecond > lastRefillSecond) {
                synchronized (this) {
                    if (nowSecond > lastRefillSecond) {
                        tokens.set(capacity);
                        lastRefillSecond = nowSecond;
                    }
                }
            }
            return tokens.getAndDecrement() > 0;
        }
    }
}
