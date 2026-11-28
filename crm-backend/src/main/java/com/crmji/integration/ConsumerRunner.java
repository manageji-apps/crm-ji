package com.crmji.integration;

import com.crmji.shared.TenantContext;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs every interested consumer in its own tenant-scoped transaction; the processed_events insert makes redelivery harmless. */
@Component
public class ConsumerRunner {
    private static final Logger log = LoggerFactory.getLogger(ConsumerRunner.class);
    private final List<EventConsumer> consumers;
    private final TransactionTemplate tx;
    private final JdbcClient jdbc;

    public ConsumerRunner(List<EventConsumer> consumers, TransactionTemplate tx, JdbcClient jdbc) {
        this.consumers = consumers; this.tx = tx; this.jdbc = jdbc;
    }

    public void deliver(Event e) {
        for (EventConsumer c : consumers) {
            if (!c.handles(e.eventType())) continue;
            TenantContext.run(e.tenantId(), () -> tx.executeWithoutResult(s -> {
                int fresh = jdbc.sql("""
                    INSERT INTO integration.processed_events (consumer, event_id, tenant_id) VALUES (:c, :e, :t)
                    ON CONFLICT DO NOTHING""").param("c", c.name()).param("e", e.eventId()).param("t", e.tenantId()).update();
                if (fresh == 0) { log.debug("duplicate delivery of {} to {} ignored", e.eventId(), c.name()); return; }
                c.handle(e);
            }));
        }
    }
}
