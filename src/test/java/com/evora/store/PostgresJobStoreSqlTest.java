package com.evora.store;

import com.evora.command.SubmitJobCommand;
import com.evora.domain.Job;
import com.evora.domain.JobStatus;
import com.evora.domain.JobSubmitResult;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class PostgresJobStoreSqlTest {

    @Test
    void claimNextJobUsesExactNowWithoutFutureLookahead() {
        List<String> executedSql = new ArrayList<>();
        DataSource ds = mockDataSource(executedSql, new AtomicInteger(0), false);
        PostgresJobStore store = new PostgresJobStore(ds);

        Optional<Job> claimed = store.claimNextJob("worker-1", "critical", 30);
        assertTrue(claimed.isEmpty());
        assertEquals(1, executedSql.size());
        String sql = executedSql.get(0);
        assertTrue(sql.contains("FOR UPDATE SKIP LOCKED"));
        assertTrue(sql.contains("scheduled_at <= NOW()"));
        assertFalse(sql.contains("INTERVAL '3 seconds'"));
    }

    @Test
    void failJobUsesSingleConnectionAndChecksWorkerIdAndRunningStatus() {
        List<String> executedSql = new ArrayList<>();
        AtomicInteger connectionCount = new AtomicInteger(0);
        DataSource ds = mockDataSource(executedSql, connectionCount, false);
        PostgresJobStore store = new PostgresJobStore(ds);

        Optional<JobStatus> outcome = store.failJob(UUID.randomUUID(), "worker-1", 1L, "boom");
        assertTrue(outcome.isEmpty());
        assertEquals(1, connectionCount.get(), "failJob must only open one connection to avoid pool deadlock");
        assertEquals(1, executedSql.size());
        String sql = executedSql.get(0);
        assertTrue(sql.contains("WHERE id = ? AND worker_id = ? AND lease_version = ? AND status = 'RUNNING'"));
        assertTrue(sql.contains("FOR UPDATE"));
    }

    @Test
    void extendLockAndCompleteJobFenceOnLeaseVersion() {
        List<String> executedSql = new ArrayList<>();
        DataSource ds = mockDataSource(executedSql, new AtomicInteger(0), false);
        PostgresJobStore store = new PostgresJobStore(ds);

        assertFalse(store.extendLock(UUID.randomUUID(), "worker-1", 2L, 30));
        assertTrue(store.completeJob(UUID.randomUUID(), "worker-1", 2L).isEmpty());
        assertEquals(2, executedSql.size());
        assertTrue(executedSql.get(0).contains("WHERE id = ? AND worker_id = ? AND lease_version = ? AND status = 'RUNNING'"));
        assertTrue(executedSql.get(1).contains("WHERE id = ? AND worker_id = ? AND lease_version = ? AND status = 'RUNNING'"));
    }

    @Test
    void getQueueStatsQueriesPostgresDirectly() {
        List<String> executedSql = new ArrayList<>();
        DataSource ds = mockDataSource(executedSql, new AtomicInteger(0), false);
        PostgresJobStore store = new PostgresJobStore(ds);

        assertTrue(store.getQueueStats().isEmpty());
        assertEquals(1, executedSql.size());
        String sql = executedSql.get(0);
        assertTrue(sql.contains("FROM jobs"));
        assertTrue(sql.contains("dlq_count"));
        assertTrue(sql.contains("GROUP BY queue"));
    }

    @Test
    void retryDlqJobGuardsOnDlqStatus() {
        List<String> executedSql = new ArrayList<>();
        DataSource ds = mockDataSource(executedSql, new AtomicInteger(0), false);
        PostgresJobStore store = new PostgresJobStore(ds);

        boolean retried = store.retryDLQJob(UUID.randomUUID());
        assertFalse(retried);
        assertTrue(executedSql.get(0).contains("WHERE id = ? AND status = 'DLQ'"));
    }

    @Test
    void insertJobIdempotentUsesOnConflictDoNothingAndAppendsOutboxEvent() {
        List<String> executedSql = new ArrayList<>();
        DataSource ds = mockDataSource(executedSql, new AtomicInteger(0), true);
        PostgresJobStore store = new PostgresJobStore(ds);

        SubmitJobCommand cmd = new SubmitJobCommand(
                UUID.randomUUID().toString(),
                "tester",
                "critical",
                "1",
                "{\"ok\":true}",
                "idem-1",
                Instant.now()
        );
        JobSubmitResult result = store.insertJobIdempotent(new Job(cmd));
        assertFalse(result.isAlreadyExists());
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("ON CONFLICT (idempotency_key) DO NOTHING")));
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("INSERT INTO job_events")));
    }

    private static DataSource mockDataSource(List<String> executedSql, AtomicInteger connectionCount, boolean returnRowOnInsert) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        connectionCount.incrementAndGet();
                        return mockConnection(executedSql, returnRowOnInsert);
                    }
                    return null;
                }
        );
    }

    private static Connection mockConnection(List<String> executedSql, boolean returnRowOnInsert) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "prepareStatement" -> {
                        String sql = (String) args[0];
                        executedSql.add(sql);
                        yield mockPreparedStatement(sql, returnRowOnInsert);
                    }
                    case "setAutoCommit", "commit", "rollback", "close" -> null;
                    default -> null;
                }
        );
    }

    private static PreparedStatement mockPreparedStatement(String sql, boolean returnRowOnInsert) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "executeQuery" -> mockResultSet(returnRowOnInsert && sql.contains("INSERT INTO jobs"));
                    case "executeUpdate" -> 0;
                    case "close" -> null;
                    default -> null;
                }
        );
    }

    private static ResultSet mockResultSet(boolean hasOneRow) {
        AtomicBoolean consumed = new AtomicBoolean(false);
        UUID id = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "next" -> hasOneRow && consumed.compareAndSet(false, true);
                    case "getObject" -> id;
                    case "getString" -> switch ((String) args[0]) {
                        case "idempotency_key" -> "idem-1";
                        case "queue" -> "critical";
                        case "payload" -> "{\"ok\":true}";
                        case "status" -> "PENDING";
                        default -> null;
                    };
                    case "getInt" -> switch ((String) args[0]) {
                        case "priority" -> 1;
                        case "max_attempts" -> 3;
                        default -> 0;
                    };
                    case "getLong" -> 0L;
                    case "getTimestamp" -> "scheduled_at".equals(args[0]) || "created_at".equals(args[0]) ? now : null;
                    case "close" -> null;
                    default -> null;
                }
        );
    }
}
