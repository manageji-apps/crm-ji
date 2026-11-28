package com.crmji.support;

import com.crmji.audit.AuditService;
import com.crmji.integration.OutboxService;
import com.crmji.shared.TenantContext;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Periodic SLA watcher (SRS 8.6 "warnings and escalations"). A database function lists tickets whose warning or breach time has passed
 * (across tenants, identifiers only); each is then handled in its own tenant-scoped transaction. Handling re-checks the ticket under a row lock and
 * records the escalation with a unique key, so running twice, or on two instances, escalates once.
 */
@Component
public class SlaMonitor {
    private static final Logger log = LoggerFactory.getLogger(SlaMonitor.class);
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final OutboxService outbox;
    private final boolean enabled;

    public SlaMonitor(JdbcClient jdbc, TransactionTemplate tx, AuditService audit, OutboxService outbox, @Value("${crm.sla.enabled:true}") boolean enabled) {
        this.jdbc = jdbc; this.tx = tx; this.audit = audit; this.outbox = outbox; this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${crm.sla.interval-ms:60000}", initialDelayString = "${crm.sla.initial-delay-ms:30000}")
    public void scheduled() {
        if (!enabled) return;
        try { runOnce(); } catch (RuntimeException e) { log.error("SLA monitor run failed", e); }
    }

    /** @return the number of escalations recorded */
    public int runOnce() {
        List<Map<String, Object>> due = jdbc.sql("SELECT tenant_id, ticket_id, kind FROM support.due_sla_alerts(200)").query().listOfRows();
        int done = 0;
        for (Map<String, Object> d : due) {
            UUID tenant = (UUID) d.get("tenant_id"), ticket = (UUID) d.get("ticket_id");
            String kind = (String) d.get("kind");
            try {
                Boolean[] fired = new Boolean[1];
                TenantContext.run(tenant, () -> fired[0] = tx.execute(s -> handle(tenant, ticket, kind)));
                if (Boolean.TRUE.equals(fired[0])) done++;
            } catch (RuntimeException e) { log.error("SLA escalation {} for ticket {} failed", kind, ticket, e); }
        }
        return done;
    }

    private boolean handle(UUID tenant, UUID ticketId, String kind) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM support.tickets WHERE id = :id FOR UPDATE").param("id", ticketId).query().listOfRows();
        if (rows.isEmpty()) return false;
        Map<String, Object> t = rows.get(0);
        if (Set.of("RESOLVED", "CLOSED").contains(t.get("status"))) return false;
        Instant now = Instant.now();
        boolean response = kind.startsWith("RESPONSE"), breach = kind.endsWith("BREACH");
        boolean first = t.get("first_response_at") == null, paused = t.get("sla_paused_at") != null;
        Object due = response ? t.get("response_due_at") : t.get("resolution_due_at"), warn = response ? t.get("response_warn_at") : t.get("resolution_warn_at");
        boolean done = (Boolean) t.get(response ? (breach ? "response_breached" : "response_warned") : (breach ? "resolution_breached" : "resolution_warned"));
        if (done || (response && !first) || (!response && paused)) return false;                  // already handled, or the clock stopped
        Object when = breach ? due : warn;
        if (when == null || TicketService.inst(when).isAfter(now)) return false;                  // not due after all (e.g. priority changed)

        int inserted = jdbc.sql("INSERT INTO support.escalations (tenant_id, ticket_id, kind, level, detail) VALUES (:t, :id, :k, :lv, :d) ON CONFLICT (ticket_id, kind) DO NOTHING")
            .param("t", tenant).param("id", ticketId).param("k", kind).param("lv", breach ? ((Number) t.get("escalation_level")).intValue() + 1 : 0)
            .param("d", (response ? "Response" : "Resolution") + (breach ? " target missed" : " target at risk") + ", due " + TicketService.inst(due)).update();
        if (inserted == 0) return false;
        String flag = response ? (breach ? "response_breached = true, response_warned = true" : "response_warned = true")
                               : (breach ? "resolution_breached = true, resolution_warned = true" : "resolution_warned = true");
        jdbc.sql("UPDATE support.tickets SET " + flag + (breach ? ", escalation_level = escalation_level + 1" : "") + ", version = version + 1, updated_at = now() WHERE id = :id")
            .param("id", ticketId).update();

        // notify through tasks (the in-app notification centre is not built yet): the assignee, and every support manager on a breach
        Set<UUID> who = new LinkedHashSet<>();
        if (t.get("assignee_id") != null) who.add((UUID) t.get("assignee_id"));
        if (breach || who.isEmpty()) who.addAll(jdbc.sql("""
            SELECT u.id FROM identity.users u WHERE u.status = 'ACTIVE' AND EXISTS (
              SELECT 1 FROM identity.user_roles ur JOIN identity.role_permissions rp ON rp.role_id = ur.role_id WHERE ur.user_id = u.id AND rp.permission_code = 'ticket.all')""")
            .query(UUID.class).list());
        String subject = (breach ? "SLA breached: " : "SLA at risk: ") + t.get("number") + (response ? " needs a first response" : " needs resolving");
        for (UUID u : who)
            jdbc.sql("""
                INSERT INTO sales.activities (tenant_id, type, subject, description, priority, due_at, owner_id, ticket_id, account_id)
                VALUES (:t, 'TASK', :s, :d, :p, now(), :o, :tk, :a)""")
                .param("t", tenant).param("s", subject).param("d", "Ticket \"" + t.get("subject") + "\" (" + t.get("priority") + "). " + (breach ? "The target has been missed." : "Most of the target time has been used."))
                .param("p", breach ? "URGENT" : "HIGH").param("o", u).param("tk", ticketId).param("a", t.get("account_id")).update();
        audit.record(breach ? "ticket.sla.breached" : "ticket.sla.warning", "ticket", ticketId, Map.of("kind", kind, "notified", who.size()));
        outbox.publish(breach ? "ticket.escalated" : "ticket.sla_warning", "ticket", ticketId, Map.of("id", ticketId, "kind", kind, "number", t.get("number")));
        return true;
    }
}
