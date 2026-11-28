package com.crmji.support;

import com.crmji.integration.Event;
import com.crmji.integration.EventConsumer;
import com.crmji.organization.SettingsService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * "Ticket created -> classify -> assign queue/agent" (SRS 8.6). When the tenant's assignment mode is AUTO an unassigned new ticket goes to the active agent
 * with the fewest open tickets. Runs behind the idempotency guard, so redelivery assigns once.
 */
@Component
class TicketAutoAssignConsumer implements EventConsumer {
    private final JdbcClient jdbc;
    private final TicketService tickets;
    private final SettingsService settings;
    TicketAutoAssignConsumer(JdbcClient jdbc, TicketService tickets, SettingsService settings) { this.jdbc = jdbc; this.tickets = tickets; this.settings = settings; }
    @Override public String name() { return "ticket-auto-assign"; }
    @Override public boolean handles(String type) { return type.equals("ticket.created"); }

    @Override public void handle(Event e) {
        if (!"AUTO".equals(settings.getString("support.assignment.mode", "AUTO"))) return;
        List<Map<String, Object>> rows = jdbc.sql("SELECT id, assignee_id, status FROM support.tickets WHERE id = :id FOR UPDATE").param("id", e.aggregateId()).query().listOfRows();
        if (rows.isEmpty() || rows.get(0).get("assignee_id") != null || !"NEW".equals(rows.get(0).get("status"))) return;
        UUID next = jdbc.sql("""
            SELECT u.id FROM identity.users u
            WHERE u.status = 'ACTIVE' AND EXISTS (
              SELECT 1 FROM identity.user_roles ur JOIN identity.role_permissions rp ON rp.role_id = ur.role_id WHERE ur.user_id = u.id AND rp.permission_code = 'ticket.write')
            ORDER BY (SELECT count(*) FROM support.tickets x WHERE x.assignee_id = u.id AND x.status NOT IN ('RESOLVED','CLOSED')), u.created_at, u.id LIMIT 1""")
            .query(UUID.class).optional().orElse(null);
        if (next != null) tickets.applyAssignment(e.aggregateId(), null, next, null, "Auto-assigned to the agent with the fewest open tickets", null);
    }
}
