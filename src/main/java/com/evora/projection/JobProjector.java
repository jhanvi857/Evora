package com.evora.projection;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;

import java.time.Instant;
import java.util.Map;

public class JobProjector {
    private final MongoCollection<Document> queueStats;
    private final MongoCollection<Document> processedOutboxEvents;

    public JobProjector(MongoClient mongoClient, String databaseName) {
        MongoDatabase db = mongoClient.getDatabase(databaseName != null && !databaseName.isBlank() ? databaseName : "evora");
        this.queueStats = db.getCollection("queue_stats");
        this.processedOutboxEvents = db.getCollection("processed_outbox_events");
    }

    public void projectEvent(long eventId, String eventType, Map<String, Object> payload) {
        if (eventType == null || payload == null) {
            return;
        }
        Object rawQueue = payload.get("queue");
        if (rawQueue == null) {
            return;
        }
        String now = Instant.now().toString();

        // Idempotency guard for at-least-once outbox delivery:
        // _id is uniquely indexed by MongoDB, so upsertedId is non-null only on first application.
        UpdateResult dedup = processedOutboxEvents.updateOne(
                Filters.eq("_id", eventId),
                Updates.combine(
                        Updates.setOnInsert("_id", eventId),
                        Updates.setOnInsert("event_type", eventType),
                        Updates.setOnInsert("processed_at", now)),
                new UpdateOptions().upsert(true));
        if (dedup.getUpsertedId() == null) {
            return;
        }

        String queue = String.valueOf(rawQueue);
        switch (eventType) {
            case "JOB_SUBMITTED", "JOB_DLQ_RETRIED" -> queueStats.updateOne(
                    Filters.eq("queue", queue),
                    Updates.combine(
                            Updates.inc("pending_count", 1),
                            Updates.set("updated_at", now)),
                    new UpdateOptions().upsert(true));
            case "JOB_COMPLETED" -> queueStats.updateOne(
                    Filters.eq("queue", queue),
                    Updates.combine(
                            Updates.inc("completed_count", 1),
                            Updates.inc("pending_count", -1),
                            Updates.set("updated_at", now)),
                    new UpdateOptions().upsert(true));
            case "JOB_MOVED_TO_DLQ" -> queueStats.updateOne(
                    Filters.eq("queue", queue),
                    Updates.combine(
                            Updates.inc("failed_count", 1),
                            Updates.inc("dlq_count", 1),
                            Updates.inc("pending_count", -1),
                            Updates.set("updated_at", now)),
                    new UpdateOptions().upsert(true));
            case "JOB_CANCELLED" -> queueStats.updateOne(
                    Filters.eq("queue", queue),
                    Updates.combine(
                            Updates.inc("cancelled_count", 1),
                            Updates.inc("pending_count", -1),
                            Updates.set("updated_at", now)),
                    new UpdateOptions().upsert(true));
            case "JOB_RETRIED", "JOB_REQUEUED" -> queueStats.updateOne(
                    Filters.eq("queue", queue),
                    Updates.combine(
                            Updates.inc("retry_count", 1),
                            Updates.set("updated_at", now)),
                    new UpdateOptions().upsert(true));
            default -> {
                // Ignore unknown event types
            }
        }
    }
}
