package com.crmji.sales;

import com.crmji.shared.EntityDef;
import java.time.OffsetDateTime;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class ActivityHook implements EntityDef.Hook {
    private final JdbcClient jdbc;
    public ActivityHook(JdbcClient jdbc) { this.jdbc = jdbc; }

    @Override public void beforeCreate(Map<String, Object> v) {
        if ("COMPLETED".equals(v.get("status"))) v.put("completed_at", OffsetDateTime.now());
    }
    @Override public void afterCreate(Map<String, Object> row) { touchAccount(row); }

    @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) {
        if (!ch.containsKey("status")) return;
        if ("COMPLETED".equals(ch.get("status"))) { if (!"COMPLETED".equals(existing.get("status"))) ch.put("completed_at", OffsetDateTime.now()); }
        else ch.put("completed_at", null);
    }
    @Override public void afterUpdate(Map<String, Object> before, Map<String, Object> after) { touchAccount(after); }

    /** Account "last activity" drives the customer-inactivity rule (SRS 13). */
    private void touchAccount(Map<String, Object> row) {
        if (row.get("account_id") == null) return;
        jdbc.sql("UPDATE sales.accounts SET last_activity_at = now() WHERE id = :a").param("a", row.get("account_id")).update();
    }
}
