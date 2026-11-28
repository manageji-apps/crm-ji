package com.crmji.sales;

import com.crmji.audit.AuditService;
import com.crmji.integration.Event;
import com.crmji.integration.EventConsumer;
import com.crmji.integration.OutboxService;
import com.crmji.organization.SettingsService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Lead assignment workflow (SRS 8.6): lead.created -> assign by the tenant's rule -> schedule the first follow-up task ->
 * start the response timer. Idempotent through the consumer runner, so a redelivered event changes nothing.
 */
@Component
class LeadAssignmentConsumer implements EventConsumer {
    private final JdbcClient jdbc;
    private final LeadService leads;
    private final SettingsService settings;
    private final AuditService audit;
    LeadAssignmentConsumer(JdbcClient jdbc, LeadService leads, SettingsService settings, AuditService audit) {
        this.jdbc = jdbc; this.leads = leads; this.settings = settings; this.audit = audit;
    }
    @Override public String name() { return "lead-assignment"; }
    @Override public boolean handles(String type) { return type.equals("lead.created"); }

    @Override public void handle(Event e) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM sales.leads WHERE id = :id FOR UPDATE").param("id", e.aggregateId()).query().listOfRows();
        if (rows.isEmpty()) return;
        Map<String, Object> lead = rows.get(0);
        if (lead.get("owner_id") == null && "ROUND_ROBIN".equals(settings.getString("lead.assignment.mode", "ROUND_ROBIN"))) {
            UUID next = jdbc.sql("""
                SELECT u.id FROM identity.users u
                WHERE u.status = 'ACTIVE' AND u.accepts_leads AND EXISTS (
                  SELECT 1 FROM identity.user_roles ur JOIN identity.role_permissions rp ON rp.role_id = ur.role_id
                  WHERE ur.user_id = u.id AND rp.permission_code = 'lead.write')
                ORDER BY u.last_assigned_at NULLS FIRST, u.created_at LIMIT 1 FOR UPDATE OF u SKIP LOCKED""").query(UUID.class).optional().orElse(null);
            if (next != null) { leads.recordAssignment(lead, next, "Round-robin assignment", null); lead = Map.of(); }
        }
        // first follow-up task and response timer, once the lead has an owner
        Map<String, Object> cur = jdbc.sql("SELECT * FROM sales.leads WHERE id = :id").param("id", e.aggregateId()).query().singleRow();
        UUID owner = (UUID) cur.get("owner_id");
        if (owner == null) return;
        int followHours = settings.getInt("lead.followup.hours", 24), respondHours = settings.getInt("lead.response.hours", 4);
        jdbc.sql("""
            INSERT INTO sales.activities (tenant_id, type, subject, description, priority, due_at, owner_id, lead_id)
            VALUES (:t, 'TASK', :s, 'Created automatically for a new lead', :p, now() + (:h || ' hours')::interval, :o, :l)""")
            .param("t", e.tenantId()).param("s", "Follow up with " + cur.get("name")).param("p", ((Number) cur.get("score")).intValue() >= 60 ? "HIGH" : "NORMAL")
            .param("h", String.valueOf(followHours)).param("o", owner).param("l", e.aggregateId()).update();
        jdbc.sql("UPDATE sales.leads SET response_due_at = now() + (:h || ' hours')::interval WHERE id = :id AND response_due_at IS NULL")
            .param("h", String.valueOf(respondHours)).param("id", e.aggregateId()).update();
        audit.record("lead.workflow.completed", "lead", e.aggregateId(), Map.of("workflow", "lead-assignment", "ownerId", owner.toString()));
    }
}

/** Customer onboarding (SRS 13): opportunity.won -> onboarding checklist tasks for the owner. */
@Component
class OnboardingConsumer implements EventConsumer {
    private static final List<String> STEPS = List.of("Kick-off call with the customer", "Collect onboarding documents", "Send welcome communication");
    private final JdbcClient jdbc;
    private final OutboxService outbox;
    OnboardingConsumer(JdbcClient jdbc, OutboxService outbox) { this.jdbc = jdbc; this.outbox = outbox; }
    @Override public String name() { return "customer-onboarding"; }
    @Override public boolean handles(String type) { return type.equals("opportunity.won"); }

    @Override public void handle(Event e) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT id, name, owner_id, account_id FROM sales.opportunities WHERE id = :id").param("id", e.aggregateId()).query().listOfRows();
        if (rows.isEmpty() || rows.get(0).get("owner_id") == null) return;
        Map<String, Object> o = rows.get(0);
        int day = 1;
        for (String step : STEPS) {
            jdbc.sql("""
                INSERT INTO sales.activities (tenant_id, type, subject, description, priority, due_at, owner_id, account_id, opportunity_id)
                VALUES (:t, 'TASK', :s, :d, 'NORMAL', now() + (:n || ' days')::interval, :o, :a, :op)""")
                .param("t", e.tenantId()).param("s", step).param("d", "Onboarding for " + o.get("name")).param("n", String.valueOf(day++ * 2))
                .param("o", o.get("owner_id")).param("a", o.get("account_id")).param("op", e.aggregateId()).update();
        }
    }
}
