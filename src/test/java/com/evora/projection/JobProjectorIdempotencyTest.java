package com.evora.projection;

import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonInt64;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class JobProjectorIdempotencyTest {

    @Test
    void duplicateOutboxDeliveryDoesNotDoubleIncrementQueueStats() {
        Set<Long> processedIds = new HashSet<>();
        AtomicInteger queueStatsUpdates = new AtomicInteger(0);

        MongoCollection<Document> processedColl = mockProcessedCollection(processedIds);
        MongoCollection<Document> statsColl = mockStatsCollection(queueStatsUpdates);
        MongoClient client = mockMongoClient(statsColl, processedColl);

        JobProjector projector = new JobProjector(client, "evora");
        Map<String, Object> payload = Map.of("queue", "critical");

        // First delivery
        projector.projectEvent(42L, "JOB_SUBMITTED", payload);
        // Simulated crash before PG markPublished -> redelivery of same eventId 42L
        projector.projectEvent(42L, "JOB_SUBMITTED", payload);
        // Different eventId
        projector.projectEvent(43L, "JOB_COMPLETED", payload);

        assertEquals(2, queueStatsUpdates.get(), "Event 42 must only be projected once despite redelivery");
    }

    @SuppressWarnings("unchecked")
    private static MongoClient mockMongoClient(MongoCollection<Document> statsColl, MongoCollection<Document> processedColl) {
        MongoDatabase db = (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(),
                new Class<?>[]{MongoDatabase.class},
                (p, m, args) -> {
                    if ("getCollection".equals(m.getName())) {
                        String name = (String) args[0];
                        return "processed_outbox_events".equals(name) ? processedColl : statsColl;
                    }
                    return null;
                });
        return (MongoClient) Proxy.newProxyInstance(
                MongoClient.class.getClassLoader(),
                new Class<?>[]{MongoClient.class},
                (p, m, args) -> "getDatabase".equals(m.getName()) ? db : null);
    }

    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> mockProcessedCollection(Set<Long> processedIds) {
        return (MongoCollection<Document>) Proxy.newProxyInstance(
                MongoCollection.class.getClassLoader(),
                new Class<?>[]{MongoCollection.class},
                (p, m, args) -> {
                    if ("updateOne".equals(m.getName())) {
                        Bson filter = (Bson) args[0];
                        Document doc = filter.toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry())
                                .entrySet().stream()
                                .collect(Document::new, (d, e) -> d.put(e.getKey(), e.getValue().asInt64().getValue()), Document::putAll);
                        long id = doc.getLong("_id");
                        boolean inserted = processedIds.add(id);
                        return inserted
                                ? UpdateResult.acknowledged(0, 0L, new BsonInt64(id))
                                : UpdateResult.acknowledged(1, 0L, null);
                    }
                    return null;
                });
    }

    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> mockStatsCollection(AtomicInteger updates) {
        return (MongoCollection<Document>) Proxy.newProxyInstance(
                MongoCollection.class.getClassLoader(),
                new Class<?>[]{MongoCollection.class},
                (p, m, args) -> {
                    if ("updateOne".equals(m.getName()) && args.length == 3 && args[2] instanceof UpdateOptions) {
                        updates.incrementAndGet();
                        return UpdateResult.acknowledged(1, 1L, null);
                    }
                    return null;
                });
    }
}
