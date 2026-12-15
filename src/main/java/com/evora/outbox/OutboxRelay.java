package com.evora.outbox;

import com.evora.projection.JobProjector;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public class OutboxRelay implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private static final String SELECT_UNPUBLISHED_SQL = """
            SELECT id, event_type, payload
            FROM job_events
            WHERE published = FALSE
            ORDER BY id ASC
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """;

    private static final String MARK_PUBLISHED_SQL = """
            UPDATE job_events
            SET published = TRUE
            WHERE id = ?
            """;

    private final DataSource dataSource;
    private final JobProjector projector;
    private final ObjectMapper objectMapper;
    private final long pollIntervalMs;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;

    public OutboxRelay(DataSource dataSource, JobProjector projector, long pollIntervalMs) {
        this.dataSource = dataSource;
        this.projector = projector;
        this.objectMapper = new ObjectMapper();
        this.pollIntervalMs = Math.max(50L, pollIntervalMs);
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        worker = new Thread(this::runLoop, "evora-outbox-relay");
        worker.setDaemon(true);
        worker.start();
    }

    private void runLoop() {
        while (running.get()) {
            try {
                int processed = relayBatch(100);
                if (processed == 0) {
                    Thread.sleep(pollIntervalMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("[OutboxRelay] Polling error: {}", e.getMessage());
                try {
                    Thread.sleep(pollIntervalMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    public int relayBatch(int batchSize) throws SQLException {
        int count = 0;
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement selectStmt = conn.prepareStatement(SELECT_UNPUBLISHED_SQL);
                 PreparedStatement markStmt = conn.prepareStatement(MARK_PUBLISHED_SQL)) {
                selectStmt.setInt(1, batchSize);
                try (ResultSet rs = selectStmt.executeQuery()) {
                    while (rs.next()) {
                        long id = rs.getLong("id");
                        String eventType = rs.getString("event_type");
                        String payloadJson = rs.getString("payload");
                        @SuppressWarnings("unchecked")
                        Map<String, Object> payload = objectMapper.readValue(payloadJson, Map.class);
                        projector.projectEvent(id, eventType, payload);
                        markStmt.setLong(1, id);
                        markStmt.addBatch();
                        count++;
                    }
                }
                if (count > 0) {
                    markStmt.executeBatch();
                }
                conn.commit();
                return count;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof SQLException sqle) {
                    throw sqle;
                }
                throw new RuntimeException("Failed to relay outbox batch", e);
            } finally {
                conn.setAutoCommit(true);
            }
        }
    }

    @Override
    public void close() {
        running.set(false);
        if (worker != null) {
            worker.interrupt();
        }
    }
}
