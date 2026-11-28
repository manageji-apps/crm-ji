package com.crmji.sales;

import com.crmji.shared.EntityDef;
import java.time.OffsetDateTime;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class ContactHook implements EntityDef.Hook {
    private final JdbcClient jdbc;
    public ContactHook(JdbcClient jdbc) { this.jdbc = jdbc; }

    @Override public void beforeCreate(Map<String, Object> v) {
        if (Boolean.TRUE.equals(v.get("consent_email")) || Boolean.TRUE.equals(v.get("consent_phone"))) v.put("consent_at", OffsetDateTime.now());
    }
    @Override public void afterCreate(Map<String, Object> row) { link(row); }
    @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) {
        boolean was = Boolean.TRUE.equals(existing.get("consent_email")) || Boolean.TRUE.equals(existing.get("consent_phone"));
        boolean now = Boolean.TRUE.equals(ch.getOrDefault("consent_email", existing.get("consent_email"))) || Boolean.TRUE.equals(ch.getOrDefault("consent_phone", existing.get("consent_phone")));
        if (now && !was) ch.put("consent_at", OffsetDateTime.now());
    }
    @Override public void afterUpdate(Map<String, Object> before, Map<String, Object> after) { link(after); }

    /** Keeps the many-to-many account link in step with the primary account. */
    private void link(Map<String, Object> row) {
        if (row.get("account_id") == null) return;
        jdbc.sql("INSERT INTO sales.account_contacts (account_id, contact_id, tenant_id, relationship) VALUES (:a, :c, :t, 'PRIMARY') ON CONFLICT DO NOTHING")
            .param("a", row.get("account_id")).param("c", row.get("id")).param("t", row.get("tenant_id")).update();
    }
}
