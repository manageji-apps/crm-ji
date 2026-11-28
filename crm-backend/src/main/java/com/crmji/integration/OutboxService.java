package com.crmji.integration;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.CorrelationIdFilter;
import com.crmji.shared.Rows;
import com.crmji.shared.TenantContext;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional outbox (SRS 8.1). Callers invoke this inside the business transaction, so the change and its event
 * commit atomically; the dispatcher forwards committed rows afterwards (at-least-once).
 */
@Service
public class OutboxService {
    private final JdbcClient jdbc;
    public OutboxService(JdbcClient jdbc) { this.jdbc = jdbc; }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID publish(String eventType, String aggregateType, Object aggregateId, Map<String, Object> data) {
        CrmPrincipal p = CrmPrincipal.current();
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO integration.outbox_events (id, tenant_id, event_type, aggregate_type, aggregate_id, correlation_id, actor_id, payload)
            VALUES (:id, :t, :et, :at, :aid, :c, :a, CAST(:p AS jsonb))""")
            .param("id", id).param("t", TenantContext.require()).param("et", eventType).param("at", aggregateType)
            .param("aid", UUID.fromString(aggregateId.toString())).param("c", CorrelationIdFilter.current())
            .param("a", p == null ? null : p.userId()).param("p", Rows.json(data == null ? Map.of() : data)).update();
        return id;
    }
}
