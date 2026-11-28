package com.crmji.integration;

import com.crmji.shared.Rows;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.postgresql.util.PGobject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Forwards committed outbox rows to the publisher. A failed publish (e.g. broker down) leaves the row PENDING with
 * exponential back-off, so nothing committed is lost; after max-attempts the row is parked as FAILED for replay.
 */
@Component
public class OutboxDispatcher {
    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);
    private final JdbcClient jdbc;
    private final EventPublisher publisher;
    private final boolean enabled;
    private final int batch, maxAttempts;

    public OutboxDispatcher(JdbcClient jdbc, EventPublisher publisher, @Value("${crm.outbox.enabled:true}") boolean enabled,
                            @Value("${crm.outbox.batch:50}") int batch, @Value("${crm.outbox.max-attempts:8}") int maxAttempts) {
        this.jdbc = jdbc; this.publisher = publisher; this.enabled = enabled; this.batch = batch; this.maxAttempts = maxAttempts;
    }

    @Scheduled(fixedDelayString = "${crm.outbox.poll-ms:1000}")
    void tick() { if (enabled) dispatchOnce(); }

    /** @return number of events handed to the publisher successfully */
    public int dispatchOnce() {
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM integration.claim_outbox(:n)").param("n", batch).query().listOfRows();
        int ok = 0;
        for (Map<String, Object> r : rows) {
            UUID id = (UUID) r.get("id");
            try {
                publisher.publish(toEvent(r));
                jdbc.sql("SELECT integration.finish_outbox(:id, true, NULL, :m)").param("id", id).param("m", maxAttempts).query().listOfRows();
                ok++;
            } catch (Exception e) {
                log.warn("outbox event {} not delivered (attempt {}): {}", id, r.get("attempts"), e.toString());
                jdbc.sql("SELECT integration.finish_outbox(:id, false, :err, :m)").param("id", id).param("err", String.valueOf(e)).param("m", maxAttempts).query().listOfRows();
            }
        }
        return ok;
    }

    private static Event toEvent(Map<String, Object> r) {
        String payload = r.get("payload") instanceof PGobject g ? g.getValue() : String.valueOf(r.get("payload"));
        return new Event((UUID) r.get("id"), (String) r.get("event_type"), ((Number) r.get("event_version")).intValue(),
                (UUID) r.get("tenant_id"), (String) r.get("aggregate_type"), (UUID) r.get("aggregate_id"),
                ((java.sql.Timestamp) r.get("occurred_at")).toInstant(), (String) r.get("correlation_id"),
                (UUID) r.get("actor_id"), (String) r.get("source"), Rows.tree(payload));
    }
}
