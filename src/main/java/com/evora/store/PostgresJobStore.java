package com.evora.store;

import com.evora.domain.Job;
import com.evora.domain.JobStatus;
import com.evora.domain.JobSubmitResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import java.util.UUID;

public class PostgresJobStore {
    private static final Calendar UTC_CAL = Calendar.getInstance(TimeZone.getTimeZone("UTC"));

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;

    public PostgresJobStore(DataSource dataSource) {
        this.dataSource = dataSource;
        this.objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    }

    public static void initializeSchema(DataSource dataSource) {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             InputStream stream = PostgresJobStore.class.getResourceAsStream("/schema.sql")) {
            if (stream == null) {
                throw new IllegalStateException("Classpath resource /schema.sql not found");
            }
            String fullSql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            for (String part : fullSql.split(";\\s*(\\r?\\n|$)")) {
                String sql = part.trim();
                if (!sql.isEmpty()) {
                    stmt.execute(sql);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize PostgreSQL schema", e);
        }
    }

    public JobSubmitResult insertJobIdempotent(Job job) {
        String insertSql = """
                INSERT INTO jobs (id, idempotency_key, queue, priority, payload, status, attempt_count, max_attempts, scheduled_at, created_at)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)
                ON CONFLICT (idempotency_key) DO NOTHING
                RETURNING *
                """;
        String selectSql = "SELECT * FROM jobs WHERE idempotency_key = ?";
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement stmt = conn.prepareStatement(insertSql)) {
                    stmt.setObject(1, job.getId());
                    stmt.setString(2, job.getIdempotencyKey());
                    stmt.setString(3, job.getQueue());
                    stmt.setInt(4, job.getPriority());
                    stmt.setString(5, job.getPayload());
                    stmt.setString(6, job.getStatus().name());
                    stmt.setInt(7, job.getAttemptCount());
                    stmt.setInt(8, job.getMaxAttempts());
                    stmt.setTimestamp(9, Timestamp.from(job.getScheduledAt()), (Calendar) UTC_CAL.clone());
                    stmt.setTimestamp(10, Timestamp.from(job.getCreatedAt()), (Calendar) UTC_CAL.clone());
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (rs.next()) {
                            Job inserted = mapJob(rs);
                            appendJobEvent(conn, inserted.getId(), "JOB_SUBMITTED", Map.of(
                                    "queue", inserted.getQueue(),
                                    "priority", inserted.getPriority(),
                                    "idempotency_key", inserted.getIdempotencyKey()
                            ));
                            conn.commit();
                            return JobSubmitResult.created(inserted);
                        }
                    }
                }

                try (PreparedStatement selectStmt = conn.prepareStatement(selectSql)) {
                    selectStmt.setString(1, job.getIdempotencyKey());
                    try (ResultSet rs = selectStmt.executeQuery()) {
                        if (rs.next()) {
                            Job existing = mapJob(rs);
                            conn.commit();
                            return JobSubmitResult.alreadyExists(existing);
                        }
                    }
                }

                throw new IllegalStateException("Idempotency conflict without existing row for key " + job.getIdempotencyKey());
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException("Failed to insert job", e);
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to insert job", e);
        }
    }

    public Optional<Job> claimNextJob(String workerId, String queue, int visibilitySeconds) {
        String sql = """
                UPDATE jobs
                SET status        = 'RUNNING',
                    worker_id     = ?,
                    locked_until  = NOW() + (? || ' seconds')::INTERVAL,
                    attempt_count = attempt_count + 1,
                    lease_version = lease_version + 1
                WHERE id = (
                    SELECT id FROM jobs
                    WHERE status       = 'PENDING'
                      AND queue        = ?
                      AND scheduled_at <= NOW()
                    ORDER BY priority ASC, scheduled_at ASC
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                )
                RETURNING *
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, workerId);
            stmt.setInt(2, visibilitySeconds);
            stmt.setString(3, queue);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapJob(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to claim job", e);
        }
        return Optional.empty();
    }

    public Optional<Job> findByIdempotencyKey(String key) {
        String sql = "SELECT * FROM jobs WHERE idempotency_key = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, key);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapJob(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to find job", e);
        }
        return Optional.empty();
    }

    public Optional<Job> findById(UUID jobId) {
        String sql = "SELECT * FROM jobs WHERE id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setObject(1, jobId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapJob(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to find job", e);
        }
        return Optional.empty();
    }

    public boolean extendLock(UUID jobId, String workerId, long leaseVersion, int visibilitySeconds) {
        String sql = """
                UPDATE jobs
                SET locked_until = NOW() + (? || ' seconds')::INTERVAL
                WHERE id = ? AND worker_id = ? AND lease_version = ? AND status = 'RUNNING'
                """;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, visibilitySeconds);
            stmt.setObject(2, jobId);
            stmt.setString(3, workerId);
            stmt.setLong(4, leaseVersion);
            return stmt.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to extend lock", e);
        }
    }

    public Optional<Job> completeJob(UUID jobId, String workerId, long leaseVersion) {
        String sql = """
                UPDATE jobs
                SET status = 'COMPLETED', completed_at = NOW(), locked_until = NULL
                WHERE id = ? AND worker_id = ? AND lease_version = ? AND status = 'RUNNING'
                RETURNING *
                """;
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setObject(1, jobId);
                stmt.setString(2, workerId);
                stmt.setLong(3, leaseVersion);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        Job job = mapJob(rs);
                        appendJobEvent(conn, jobId, "JOB_COMPLETED", Map.of(
                                "worker_id", workerId,
                                "lease_version", leaseVersion,
                                "queue", job.getQueue()
                        ));
                        conn.commit();
                        return Optional.of(job);
                    }
                }
                conn.rollback();
                return Optional.empty();
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException("Failed to complete job", e);
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to complete job", e);
        }
    }

    public Optional<JobStatus> failJob(UUID jobId, String workerId, long leaseVersion, String error) {
        String selectForUpdate = """
                SELECT attempt_count, max_attempts, queue
                FROM jobs
                WHERE id = ? AND worker_id = ? AND lease_version = ? AND status = 'RUNNING'
                FOR UPDATE
                """;
        String dlqSql = "UPDATE jobs SET status = 'DLQ', locked_until = NULL, last_error = ? WHERE id = ? AND worker_id = ? AND lease_version = ? AND status = 'RUNNING'";
        String retrySql = """
                UPDATE jobs
                SET status = 'PENDING',
                    worker_id = NULL,
                    locked_until = NULL,
                    scheduled_at = NOW() + (? || ' seconds')::INTERVAL,
                    last_error = ?
                WHERE id = ? AND worker_id = ? AND lease_version = ? AND status = 'RUNNING'
                """;
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement selectStmt = conn.prepareStatement(selectForUpdate)) {
                selectStmt.setObject(1, jobId);
                selectStmt.setString(2, workerId);
                selectStmt.setLong(3, leaseVersion);
                int currentAttempt;
                int maxAttempts;
                String queue;
                try (ResultSet rs = selectStmt.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return Optional.empty();
                    }
                    currentAttempt = rs.getInt("attempt_count");
                    maxAttempts = rs.getInt("max_attempts");
                    queue = rs.getString("queue");
                }

                String safeError = error != null ? error : "Unknown error";
                JobStatus nextStatus;
                if (currentAttempt >= maxAttempts) {
                    try (PreparedStatement stmt = conn.prepareStatement(dlqSql)) {
                        stmt.setString(1, safeError);
                        stmt.setObject(2, jobId);
                        stmt.setString(3, workerId);
                        stmt.setLong(4, leaseVersion);
                        if (stmt.executeUpdate() != 1) {
                            conn.rollback();
                            return Optional.empty();
                        }
                    }
                    appendJobEvent(conn, jobId, "JOB_MOVED_TO_DLQ", Map.of(
                            "queue", queue,
                            "worker_id", workerId,
                            "error", safeError,
                            "attempts", currentAttempt
                    ));
                    nextStatus = JobStatus.DLQ;
                } else {
                    int backoffSeconds = Math.min(60, Math.max(1, currentAttempt) * 2);
                    try (PreparedStatement stmt = conn.prepareStatement(retrySql)) {
                        stmt.setInt(1, backoffSeconds);
                        stmt.setString(2, safeError);
                        stmt.setObject(3, jobId);
                        stmt.setString(4, workerId);
                        stmt.setLong(5, leaseVersion);
                        if (stmt.executeUpdate() != 1) {
                            conn.rollback();
                            return Optional.empty();
                        }
                    }
                    appendJobEvent(conn, jobId, "JOB_RETRIED", Map.of(
                            "queue", queue,
                            "worker_id", workerId,
                            "error", safeError,
                            "backoff_seconds", backoffSeconds,
                            "attempt", currentAttempt
                    ));
                    nextStatus = JobStatus.PENDING;
                }

                conn.commit();
                return Optional.of(nextStatus);
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException("Failed to fail job", e);
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to fail job", e);
        }
    }

    public int sweepExpiredLocks(int batchLimit) {
        String selectExpired = """
                SELECT id, queue, attempt_count, max_attempts
                FROM jobs
                WHERE status = 'RUNNING' AND locked_until < NOW()
                FOR UPDATE SKIP LOCKED
                LIMIT ?
                """;
        String dlqSql = "UPDATE jobs SET status = 'DLQ', locked_until = NULL, last_error = 'Lock expired after max attempts' WHERE id = ? AND status = 'RUNNING'";
        String requeueSql = "UPDATE jobs SET status = 'PENDING', worker_id = NULL, locked_until = NULL, scheduled_at = NOW() WHERE id = ? AND status = 'RUNNING'";

        int swept = 0;
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement selectStmt = conn.prepareStatement(selectExpired)) {
                selectStmt.setInt(1, batchLimit);
                try (ResultSet rs = selectStmt.executeQuery()) {
                    while (rs.next()) {
                        UUID jobId = (UUID) rs.getObject("id");
                        String queue = rs.getString("queue");
                        int attempts = rs.getInt("attempt_count");
                        int maxAttempts = rs.getInt("max_attempts");

                        if (attempts >= maxAttempts) {
                            try (PreparedStatement stmt = conn.prepareStatement(dlqSql)) {
                                stmt.setObject(1, jobId);
                                stmt.executeUpdate();
                            }
                            appendJobEvent(conn, jobId, "JOB_MOVED_TO_DLQ", Map.of(
                                    "queue", queue,
                                    "reason", "lock_expired",
                                    "attempts", attempts
                            ));
                        } else {
                            try (PreparedStatement stmt = conn.prepareStatement(requeueSql)) {
                                stmt.setObject(1, jobId);
                                stmt.executeUpdate();
                            }
                            appendJobEvent(conn, jobId, "JOB_REQUEUED", Map.of(
                                    "queue", queue,
                                    "reason", "lock_expired",
                                    "attempt", attempts
                            ));
                        }
                        swept++;
                    }
                }
                conn.commit();
                return swept;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException("Failed to sweep expired locks", e);
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to sweep expired locks", e);
        }
    }

    public boolean cancelJob(UUID jobId, String reason) {
        String sql = """
                UPDATE jobs
                SET status = 'CANCELLED', last_error = ?, worker_id = NULL, locked_until = NULL
                WHERE id = ? AND status IN ('PENDING', 'RUNNING')
                RETURNING *
                """;
        String safeReason = reason != null ? reason : "Cancelled by user";
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, safeReason);
                stmt.setObject(2, jobId);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        Job job = mapJob(rs);
                        appendJobEvent(conn, jobId, "JOB_CANCELLED", Map.of(
                                "queue", job.getQueue(),
                                "reason", safeReason
                        ));
                        conn.commit();
                        return true;
                    }
                }
                conn.rollback();
                return false;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException("Failed to cancel job", e);
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to cancel job", e);
        }
    }

    public boolean retryDLQJob(UUID jobId) {
        String sql = """
                UPDATE jobs
                SET status = 'PENDING', attempt_count = 0, worker_id = NULL, locked_until = NULL, scheduled_at = NOW()
                WHERE id = ? AND status = 'DLQ'
                RETURNING *
                """;
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setObject(1, jobId);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        Job job = mapJob(rs);
                        appendJobEvent(conn, jobId, "JOB_DLQ_RETRIED", Map.of("queue", job.getQueue()));
                        conn.commit();
                        return true;
                    }
                }
                conn.rollback();
                return false;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException("Failed to retry DLQ job", e);
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to retry DLQ job", e);
        }
    }

    public List<Job> findAllJobs(int limit) {
        String sql = "SELECT * FROM jobs ORDER BY created_at DESC LIMIT ?";
        List<Job> jobs = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, limit);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    jobs.add(mapJob(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to find all jobs", e);
        }
        return jobs;
    }

    public List<Job> findDLQJobs(int limit, int offset) {
        String sql = "SELECT * FROM jobs WHERE status = 'DLQ' ORDER BY created_at DESC LIMIT ? OFFSET ?";
        List<Job> jobs = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, limit);
            stmt.setInt(2, offset);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    jobs.add(mapJob(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to find DLQ jobs", e);
        }
        return jobs;
    }

    public int retryAllDLQJobs() {
        String sql = "UPDATE jobs SET status = 'PENDING', attempt_count = 0, worker_id = NULL, locked_until = NULL, scheduled_at = NOW() WHERE status = 'DLQ' RETURNING id, queue";
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement stmt = conn.prepareStatement(sql);
                 ResultSet rs = stmt.executeQuery()) {
                int count = 0;
                while (rs.next()) {
                    appendJobEvent(conn, (UUID) rs.getObject("id"), "JOB_DLQ_RETRIED", Map.of("queue", rs.getString("queue")));
                    count++;
                }
                conn.commit();
                return count;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof RuntimeException re) {
                    throw re;
                }
                throw new RuntimeException("Failed to retry all DLQ jobs", e);
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to retry all DLQ jobs", e);
        }
    }

    public int purgeDLQJobs() {
        String sql = "DELETE FROM jobs WHERE status = 'DLQ'";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            return stmt.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to purge DLQ jobs", e);
        }
    }

    public List<Map<String, Object>> getQueueStats() {
        String sql = """
                SELECT queue,
                       COUNT(*) FILTER (WHERE status = 'PENDING') AS pending_count,
                       COUNT(*) FILTER (WHERE status = 'RUNNING') AS running_count,
                       COUNT(*) FILTER (WHERE status = 'COMPLETED') AS completed_count,
                       COUNT(*) FILTER (WHERE status = 'COMPLETED' AND completed_at >= NOW() - INTERVAL '1 hour') AS completed_last_1h,
                       COUNT(*) FILTER (WHERE status = 'DLQ') AS dlq_count,
                       COUNT(*) FILTER (WHERE status = 'DLQ') AS failed_count,
                       COUNT(*) FILTER (WHERE status = 'CANCELLED') AS cancelled_count,
                       COALESCE(SUM(GREATEST(attempt_count - 1, 0)), 0) AS retry_count
                FROM jobs
                GROUP BY queue
                ORDER BY queue ASC
                """;
        List<Map<String, Object>> stats = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> row = new HashMap<>();
                row.put("queue", rs.getString("queue"));
                row.put("pending_count", rs.getLong("pending_count"));
                row.put("running_count", rs.getLong("running_count"));
                row.put("completed_count", rs.getLong("completed_count"));
                row.put("completed_last_1h", rs.getLong("completed_last_1h"));
                row.put("dlq_count", rs.getLong("dlq_count"));
                row.put("failed_count", rs.getLong("failed_count"));
                row.put("cancelled_count", rs.getLong("cancelled_count"));
                row.put("retry_count", rs.getLong("retry_count"));
                stats.add(row);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to compute queue stats", e);
        }
        return stats;
    }

    public void truncateAllData() {
        String sql = "TRUNCATE TABLE jobs, job_events CASCADE";
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to truncate data", e);
        }
    }

    public List<Map<String, Object>> findEventsByJobId(UUID jobId) {
        String sql = "SELECT * FROM job_events WHERE job_id = ? ORDER BY occurred_at ASC, id ASC";
        List<Map<String, Object>> events = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setObject(1, jobId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> event = new HashMap<>();
                    event.put("id", rs.getLong("id"));
                    event.put("job_id", rs.getObject("job_id").toString());
                    event.put("event_type", rs.getString("event_type"));
                    event.put("payload", objectMapper.readValue(rs.getString("payload"), Map.class));
                    event.put("occurred_at", rs.getTimestamp("occurred_at").toInstant().toString());
                    events.add(event);
                }
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to find job events", e);
        }
        return events;
    }

    private void appendJobEvent(Connection conn, UUID jobId, String eventType, Object payload) throws SQLException {
        String sql = "INSERT INTO job_events (job_id, event_type, payload, published) VALUES (?, ?, ?::jsonb, FALSE)";
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setObject(1, jobId);
            stmt.setString(2, eventType);
            stmt.setString(3, objectMapper.writeValueAsString(payload));
            stmt.executeUpdate();
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize job event payload", e);
        }
    }

    private Job mapJob(ResultSet rs) throws SQLException {
        Job job = new Job();
        job.setId((UUID) rs.getObject("id"));
        job.setIdempotencyKey(rs.getString("idempotency_key"));
        job.setQueue(rs.getString("queue"));
        job.setPriority(rs.getInt("priority"));
        job.setPayload(rs.getString("payload"));
        job.setStatus(JobStatus.valueOf(rs.getString("status")));
        job.setAttemptCount(rs.getInt("attempt_count"));
        job.setMaxAttempts(rs.getInt("max_attempts"));
        job.setLeaseVersion(rs.getLong("lease_version"));
        job.setWorkerId(rs.getString("worker_id"));

        Timestamp lockedUntil = rs.getTimestamp("locked_until", (Calendar) UTC_CAL.clone());
        if (lockedUntil != null) {
            job.setLockedUntil(lockedUntil.toInstant());
        }
        Timestamp scheduledAt = rs.getTimestamp("scheduled_at", (Calendar) UTC_CAL.clone());
        if (scheduledAt != null) {
            job.setScheduledAt(scheduledAt.toInstant());
        }
        Timestamp completedAt = rs.getTimestamp("completed_at", (Calendar) UTC_CAL.clone());
        if (completedAt != null) {
            job.setCompletedAt(completedAt.toInstant());
        }
        job.setLastError(rs.getString("last_error"));

        Timestamp createdAt = rs.getTimestamp("created_at", (Calendar) UTC_CAL.clone());
        if (createdAt != null) {
            job.setCreatedAt(createdAt.toInstant());
        }
        return job;
    }
}
