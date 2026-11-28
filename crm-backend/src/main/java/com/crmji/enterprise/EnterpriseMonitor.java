package com.crmji.enterprise;

import com.crmji.audit.AuditService;
import com.crmji.integration.OutboxService;
import com.crmji.shared.TenantContext;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Daily-style sweep for date-driven business rules (SRS 6 contract expiry / renewal, 22 renewal opportunity creation): a database function lists
 * what is due across tenants (identifiers only); each item is handled in its own tenant-scoped transaction, re-checked under a row lock so a second run
 * or a second instance does nothing twice. Also applies chat retention.
 */
@Component
public class EnterpriseMonitor {
    private static final Logger log = LoggerFactory.getLogger(EnterpriseMonitor.class);
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AuditService audit;
    private final OutboxService outbox;
    private final ChatService chat;
    private final boolean enabled;

    public EnterpriseMonitor(JdbcClient jdbc, TransactionTemplate tx, AuditService audit, OutboxService outbox, ChatService chat, @Value("${crm.enterprise.monitor.enabled:true}") boolean enabled) {
        this.jdbc = jdbc; this.tx = tx; this.audit = audit; this.outbox = outbox; this.chat = chat; this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${crm.enterprise.monitor.interval-ms:900000}", initialDelayString = "${crm.enterprise.monitor.initial-delay-ms:60000}")
    public void scheduled() {
        if (!enabled) return;
        try { runOnce(); } catch (RuntimeException e) { log.error("enterprise monitor run failed", e); }
    }

    /** @return number of items handled */
    public int runOnce() {
        int done = 0;
        for (Map<String, Object> d : jdbc.sql("SELECT tenant_id, kind, record_id FROM sales.due_renewals(200)").query().listOfRows()) {
            UUID tenant = (UUID) d.get("tenant_id"), id = (UUID) d.get("record_id");
            String kind = (String) d.get("kind");
            try {
                Boolean[] ok = new Boolean[1];
                TenantContext.run(tenant, () -> ok[0] = tx.execute(s -> switch (kind) {
                    case "CONTRACT_NOTICE" -> contractNotice(id);
                    case "CONTRACT_EXPIRED" -> contractExpired(id);
                    default -> subscriptionRenewal(id);
                }));
                if (Boolean.TRUE.equals(ok[0])) done++;
            } catch (RuntimeException e) { log.error("{} for {} failed", kind, id, e); }
        }
        return done;
    }

    private boolean contractNotice(UUID id) {
        List<Map<String, Object>> r = jdbc.sql("SELECT * FROM sales.contracts WHERE id = :id AND notice_sent_at IS NULL AND status IN ('SIGNED','ACTIVE') FOR UPDATE").param("id", id).query().listOfRows();
        if (r.isEmpty()) return false;
        Map<String, Object> c = r.get(0);
        jdbc.sql("UPDATE sales.contracts SET notice_sent_at = now() WHERE id = :id").param("id", id).update();
        UUID owner = (UUID) c.get("owner_id");
        if (owner != null) {
            jdbc.sql("""
                INSERT INTO sales.activities (tenant_id, type, subject, description, priority, due_at, owner_id, account_id)
                VALUES (:t, 'TASK', :s, :d, 'HIGH', now() + interval '3 days', :o, :a)""")
                .param("t", TenantContext.require()).param("s", "Contract " + c.get("number") + " expires on " + c.get("end_date") + ": start the renewal")
                .param("d", "The contract \"" + c.get("title") + "\" ends within its " + c.get("renewal_notice_days") + "-day renewal notice window.").param("o", owner).param("a", c.get("account_id")).update();
            chat.notify(owner, "CONTRACT_EXPIRING", "Contract " + c.get("number") + " expires on " + c.get("end_date"), (String) c.get("title"), "contract", id);
        }
        audit.write(TenantContext.require(), null, "system", "contract.renewal_notice", "contract", id, "SUCCESS", null, null, Map.of("number", c.get("number")));
        outbox.publish("contract.expiring", "contract", id, Map.of("id", id, "number", c.get("number")));
        return true;
    }

    private boolean contractExpired(UUID id) {
        int n = jdbc.sql("UPDATE sales.contracts SET status = 'EXPIRED', updated_at = now(), version = version + 1 WHERE id = :id AND status IN ('SIGNED','ACTIVE') AND end_date < current_date").param("id", id).update();
        if (n == 0) return false;
        audit.write(TenantContext.require(), null, "system", "contract.expired", "contract", id, "SUCCESS", null, null, Map.of());
        outbox.publish("contract.expired", "contract", id, Map.of("id", id));
        return true;
    }

    /** A renewal opportunity (SRS 23) is created once per subscription, in the default pipeline's first stage, owned by the subscription owner. */
    private boolean subscriptionRenewal(UUID id) {
        List<Map<String, Object>> r = jdbc.sql("SELECT * FROM sales.subscriptions WHERE id = :id AND renewal_opportunity_id IS NULL AND status IN ('ACTIVE','TRIAL') FOR UPDATE").param("id", id).query().listOfRows();
        if (r.isEmpty()) return false;
        Map<String, Object> s = r.get(0);
        List<Map<String, Object>> stage = jdbc.sql("SELECT s.id AS stage_id, s.pipeline_id, s.probability FROM sales.pipeline_stages s JOIN sales.pipelines p ON p.id = s.pipeline_id WHERE p.is_default AND p.active ORDER BY s.position LIMIT 1")
            .query().listOfRows();
        if (stage.isEmpty()) return false;
        UUID owner = s.get("owner_id") != null ? (UUID) s.get("owner_id") : jdbc.sql("SELECT id FROM identity.users WHERE status = 'ACTIVE' ORDER BY created_at LIMIT 1").query(UUID.class).optional().orElse(null);
        if (owner == null) return false;
        UUID opp = jdbc.sql("""
            INSERT INTO sales.opportunities (tenant_id, name, account_id, pipeline_id, stage_id, amount, currency, expected_close_date, probability, owner_id, description)
            VALUES (:t, :n, :a, :p, :st, :am, :cur, :d, :pr, :o, 'Created automatically from a subscription renewal date') RETURNING id""")
            .param("t", TenantContext.require()).param("n", "Renewal: " + s.get("plan")).param("a", s.get("account_id")).param("p", stage.get(0).get("pipeline_id")).param("st", stage.get(0).get("stage_id"))
            .param("am", s.get("amount")).param("cur", s.get("currency")).param("d", s.get("renewal_date")).param("pr", stage.get(0).get("probability")).param("o", owner).query(UUID.class).single();
        jdbc.sql("UPDATE sales.subscriptions SET renewal_opportunity_id = :o WHERE id = :id").param("o", opp).param("id", id).update();
        chat.notify(owner, "RENEWAL", "Renewal opportunity created for " + s.get("plan"), null, "opportunity", opp);
        audit.write(TenantContext.require(), null, "system", "subscription.renewal_opportunity", "subscription", id, "SUCCESS", null, null, Map.of("opportunityId", opp.toString()));
        outbox.publish("opportunity.created", "opportunity", opp, Map.of("id", opp, "source", "subscription-renewal"));
        return true;
    }
}
