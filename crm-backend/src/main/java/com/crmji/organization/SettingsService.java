package com.crmji.organization;

import com.crmji.shared.Rows;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import org.postgresql.util.PGobject;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Tenant-configurable business rules (SRS 13): thresholds, timers and modes are read here, never hard-coded in workflows. */
@Service
public class SettingsService {
    private final JdbcClient jdbc;
    public SettingsService(JdbcClient jdbc) { this.jdbc = jdbc; }

    public JsonNode get(String key) {
        return jdbc.sql("SELECT value FROM organization.settings WHERE key = :k").param("k", key).query().listOfRows().stream().findFirst()
            .map(r -> Rows.tree(((PGobject) r.get("value")).getValue())).orElse(null);
    }
    public boolean getBool(String key, boolean def) { JsonNode n = get(key); return n != null && n.isBoolean() ? n.asBoolean() : def; }
    public int getInt(String key, int def) { JsonNode n = get(key); return n != null && n.isNumber() ? n.asInt() : def; }
    public String getString(String key, String def) { JsonNode n = get(key); return n != null && n.isTextual() ? n.asText() : def; }

    public Map<String, Object> all() {
        Map<String, Object> m = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.sql("SELECT key, value FROM organization.settings ORDER BY key").query().listOfRows())
            m.put((String) r.get("key"), Rows.tree(((PGobject) r.get("value")).getValue()));
        return m;
    }
    public void put(String key, Object value, java.util.UUID by) {
        jdbc.sql("""
            INSERT INTO organization.settings (tenant_id, key, value, updated_by) VALUES (platform.current_tenant(), :k, CAST(:v AS jsonb), :u)
            ON CONFLICT (tenant_id, key) DO UPDATE SET value = EXCLUDED.value, updated_at = now(), updated_by = EXCLUDED.updated_by""")
            .param("k", key).param("v", Rows.json(value)).param("u", by).update();
    }
}
