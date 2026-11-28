package com.crmji.sales;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.EntityDef;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Lead rules: validation-time scoring, consent timestamp, duplicate flagging, history, converted leads are read-only. */
@Component
public class LeadHook implements EntityDef.Hook {
    private final JdbcClient jdbc;
    public LeadHook(JdbcClient jdbc) { this.jdbc = jdbc; }

    /** Simple transparent score 0-100 (weights are a v1 default; tenant-level scoring models come with the intelligence phase). */
    public static int score(Map<String, Object> v) {
        return Math.min(100, factors(v).stream().mapToInt(f -> (int) f.get("points")).sum());
    }

    /** The score broken into named parts (SRS 5.16: a score must be explainable). Each entry: factor, points earned, points possible. */
    public static java.util.List<Map<String, Object>> factors(Map<String, Object> v) {
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
        add(out, "E-mail address given", v.get("email") != null ? 15 : 0, 15);
        add(out, "Phone number given", v.get("phone") != null ? 15 : 0, 15);
        add(out, "Company known", v.get("company") != null ? 10 : 0, 10);
        add(out, "Job title known", v.get("job_title") != null ? 5 : 0, 5);
        add(out, "Requirements described (20+ characters)", v.get("requirements") instanceof String r && r.length() >= 20 ? 10 : 0, 10);
        add(out, "Lead source known", v.get("source_id") != null ? 5 : 0, 5);
        add(out, "Marketing consent given", Boolean.TRUE.equals(v.get("consent_marketing")) ? 5 : 0, 5);
        int val = 0;
        if (v.get("estimated_value") instanceof BigDecimal b) {
            if (b.compareTo(new BigDecimal("1000000")) >= 0) val = 25; else if (b.compareTo(new BigDecimal("100000")) >= 0) val = 15; else if (b.signum() > 0) val = 5;
        }
        add(out, "Estimated value (5 / 15 / 25 points)", val, 25);
        add(out, "Rated hot or warm", "HOT".equals(v.get("rating")) ? 10 : "WARM".equals(v.get("rating")) ? 5 : 0, 10);
        return out;
    }
    private static void add(java.util.List<Map<String, Object>> out, String factor, int points, int possible) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("factor", factor); m.put("points", points); m.put("possible", possible);
        out.add(m);
    }

    @Override public void beforeCreate(Map<String, Object> v) {
        v.put("score", score(v));
        if (Boolean.TRUE.equals(v.get("consent_marketing"))) v.put("consent_at", OffsetDateTime.now());
        UUID dup = duplicateOf(null, (String) v.get("email"), (String) v.get("phone"));
        if (dup != null) v.put("duplicate_of", dup);
    }

    @Override public void afterCreate(Map<String, Object> row) {
        jdbc.sql("INSERT INTO sales.lead_status_history (tenant_id, lead_id, from_status, to_status, changed_by) VALUES (:t, :l, NULL, 'NEW', :u)")
            .param("t", row.get("tenant_id")).param("l", row.get("id")).param("u", CrmPrincipal.require().userId()).update();
    }

    @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) {
        if ("CONVERTED".equals(existing.get("status"))) throw ApiException.conflict("LEAD_CONVERTED", "A converted lead can no longer be edited");
        Map<String, Object> merged = new HashMap<>(existing);
        merged.putAll(ch);
        ch.put("score", score(merged));
        if (Boolean.TRUE.equals(ch.get("consent_marketing")) && !Boolean.TRUE.equals(existing.get("consent_marketing"))) ch.put("consent_at", OffsetDateTime.now());
        if (ch.containsKey("email") || ch.containsKey("phone")) {
            UUID dup = duplicateOf((UUID) existing.get("id"), (String) merged.get("email"), (String) merged.get("phone"));
            ch.put("duplicate_of", dup);
        }
    }

    /** Oldest other lead or contact-bearing match on e-mail (case-insensitive) or phone (digits only). */
    public UUID duplicateOf(UUID self, String email, String phone) {
        String digits = phone == null ? null : phone.replaceAll("\\D", "");
        if (digits != null && digits.length() < 7) digits = null;
        if (email == null && digits == null) return null;
        return jdbc.sql("""
            SELECT id FROM sales.leads
            WHERE (CAST(:self AS text) IS NULL OR CAST(id AS text) <> CAST(:self AS text)) AND status <> 'CONVERTED'
              AND ((CAST(:email AS text) IS NOT NULL AND lower(email) = lower(CAST(:email AS text)))
                   OR (CAST(:digits AS text) IS NOT NULL AND regexp_replace(coalesce(phone,''), '\\D', '', 'g') = CAST(:digits AS text)))
            ORDER BY created_at LIMIT 1""")
            .param("self", self == null ? null : self.toString()).param("email", email).param("digits", digits).query(UUID.class).optional().orElse(null);
    }
}
