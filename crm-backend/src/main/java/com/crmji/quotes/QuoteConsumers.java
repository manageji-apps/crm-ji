package com.crmji.quotes;

import com.crmji.integration.Event;
import com.crmji.integration.EventConsumer;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Follow-up tasks for the quotation owner (SRS 8.6): approved -> "send it to the customer", rejected -> "revise it" with the
 * approver's comment. Runs behind the idempotency guard, so a redelivered event cannot create a second task.
 */
@Component
class QuoteFollowUpConsumer implements EventConsumer {
    private final JdbcClient jdbc;
    QuoteFollowUpConsumer(JdbcClient jdbc) { this.jdbc = jdbc; }
    @Override public String name() { return "quotation-follow-up"; }
    @Override public boolean handles(String type) { return type.equals("quotation.approved") || type.equals("quotation.rejected"); }

    @Override public void handle(Event e) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT id, number, name, owner_id, account_id, opportunity_id FROM quotes.quotations WHERE id = :id")
            .param("id", e.aggregateId()).query().listOfRows();
        if (rows.isEmpty()) return;
        Map<String, Object> q = rows.get(0);
        boolean approved = e.eventType().equals("quotation.approved");
        String comment = e.data() != null && e.data().hasNonNull("comment") ? e.data().get("comment").asText() : null;
        jdbc.sql("""
            INSERT INTO sales.activities (tenant_id, type, subject, description, priority, due_at, owner_id, account_id, opportunity_id)
            VALUES (:t, 'TASK', :s, :d, :p, now() + interval '1 day', :o, :a, :op)""")
            .param("t", e.tenantId()).param("s", (approved ? "Send quotation " : "Revise quotation ") + q.get("number"))
            .param("d", approved ? "Quotation \"" + q.get("name") + "\" is approved and ready to send to the customer."
                                 : "Quotation \"" + q.get("name") + "\" was rejected." + (comment == null ? "" : " Approver's comment: " + comment))
            .param("p", approved ? "NORMAL" : "HIGH").param("o", q.get("owner_id")).param("a", q.get("account_id")).param("op", q.get("opportunity_id")).update();
    }
}
