package com.evora.client;

import com.evora.domain.Job;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class EvoraClient {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private final String baseUrl;
    private final String apiKey;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public EvoraClient(String baseUrl) {
        this(baseUrl, null);
    }

    public EvoraClient(String baseUrl, String apiKey) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("baseUrl must not be blank");
        }
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    public static EvoraClient create(String baseUrl) {
        return new EvoraClient(baseUrl);
    }

    public static EvoraClient create(String baseUrl, String apiKey) {
        return new EvoraClient(baseUrl, apiKey);
    }

    public Job enqueue(JobRequest request) throws IOException, InterruptedException {
        if (request == null) {
            throw new IllegalArgumentException("JobRequest must not be null");
        }
        String jsonPayload = objectMapper.writeValueAsString(Map.of(
                "queue", request.getQueue(),
                "priority", request.getPriority(),
                "payload", request.getPayload(),
                "idempotencyKey", request.getIdempotencyKey()
        ));

        HttpRequest httpRequest = requestBuilder(baseUrl + "/jobs")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                .build();

        HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() == 200 || response.statusCode() == 201) {
            String body = response.body();
            Map<String, Object> map = objectMapper.readValue(body, new TypeReference<>() {});
            if (Boolean.TRUE.equals(map.get("already_exists"))) {
                return objectMapper.convertValue(map.get("job"), Job.class);
            }
            return objectMapper.readValue(body, Job.class);
        }
        throw new IOException("Failed to enqueue job. Server responded with status " + response.statusCode() + ": " + response.body());
    }

    public Optional<Job> pollNextJob(String workerId) throws IOException, InterruptedException {
        return pollNextJob(workerId, null);
    }

    public Optional<Job> pollNextJob(String workerId, String queue) throws IOException, InterruptedException {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        StringBuilder url = new StringBuilder(baseUrl)
                .append("/jobs/poll?worker_id=")
                .append(URLEncoder.encode(workerId, StandardCharsets.UTF_8));
        if (queue != null && !queue.isBlank()) {
            url.append("&queue=").append(URLEncoder.encode(queue, StandardCharsets.UTF_8));
        }

        HttpRequest request = requestBuilder(url.toString())
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 200) {
            return Optional.of(objectMapper.readValue(response.body(), Job.class));
        } else if (response.statusCode() == 404) {
            return Optional.empty();
        }
        throw new IOException("Poll request failed with status " + response.statusCode());
    }

    public enum HeartbeatResult {
        RENEWED,
        EVICTED,
        TRANSIENT_ERROR
    }

    public HeartbeatResult heartbeat(String jobId, String workerId, long leaseVersion) throws IOException, InterruptedException {
        String url = baseUrl + "/jobs/" + encodePathSegment(jobId) + "/heartbeat";
        String body = objectMapper.writeValueAsString(Map.of(
                "worker_id", workerId,
                "lease_version", leaseVersion));
        HttpRequest request = requestBuilder(url)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 200) {
            return HeartbeatResult.RENEWED;
        }
        String responseBody = response.body();
        if ((response.statusCode() == 400 || response.statusCode() == 404 || response.statusCode() == 409)
                && responseBody != null && responseBody.contains("JOB_EVICTED")) {
            return HeartbeatResult.EVICTED;
        }
        return HeartbeatResult.TRANSIENT_ERROR;
    }

    public boolean complete(String jobId, String workerId, long leaseVersion) throws IOException, InterruptedException {
        String url = baseUrl + "/jobs/" + encodePathSegment(jobId) + "/complete";
        String body = objectMapper.writeValueAsString(Map.of(
                "worker_id", workerId,
                "lease_version", leaseVersion));
        HttpRequest request = requestBuilder(url)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200;
    }

    public boolean fail(String jobId, String workerId, long leaseVersion, String error) throws IOException, InterruptedException {
        String url = baseUrl + "/jobs/" + encodePathSegment(jobId) + "/fail";
        String body = objectMapper.writeValueAsString(Map.of(
                "worker_id", workerId,
                "lease_version", leaseVersion,
                "error", error != null ? error : "Unknown error"));
        HttpRequest request = requestBuilder(url)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200;
    }

    public boolean cancel(String jobId, String reason) throws IOException, InterruptedException {
        String url = baseUrl + "/jobs/" + encodePathSegment(jobId) + "/cancel";
        String body = objectMapper.writeValueAsString(Map.of("reason", reason != null ? reason : "Cancelled via SDK"));
        HttpRequest request = requestBuilder(url)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200;
    }

    public List<Job> getDLQJobs() throws IOException, InterruptedException {
        String url = baseUrl + "/jobs/dlq";
        HttpRequest request = requestBuilder(url).GET().build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Failed to fetch DLQ jobs: HTTP " + response.statusCode());
        }
        return objectMapper.readValue(response.body(), new TypeReference<>() {});
    }

    public List<Job> getAllJobs() throws IOException, InterruptedException {
        String url = baseUrl + "/system/jobs";
        HttpRequest request = requestBuilder(url).GET().build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Failed to fetch jobs: HTTP " + response.statusCode());
        }
        return objectMapper.readValue(response.body(), new TypeReference<>() {});
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    private HttpRequest.Builder requestBuilder(String url) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(REQUEST_TIMEOUT);
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("X-API-Key", apiKey);
        }
        return builder;
    }

    private static String encodePathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
