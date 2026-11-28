package com.crmji.organization;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.EntityDef;
import com.crmji.shared.Field;
import com.crmji.shared.Rows;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Organization profile, tenant settings and the tenant's business rules (SRS 5.1). */
@RestController
@RequestMapping("/api/v1")
public class OrganizationController {
    /** Settings a tenant administrator may change, with the type each must have. */
    private static final Map<String, Class<?>> KNOWN = Map.of(
        "lead.assignment.mode", String.class, "lead.followup.hours", Integer.class, "lead.response.hours", Integer.class,
        "alert.inactive.days", Integer.class, "quote.approval.self_approval", Boolean.class,
        "support.hours.start", String.class, "support.hours.end", String.class, "support.hours.days", String.class,
        "support.sla.pause_statuses", String.class, "support.assignment.mode", String.class);

    private final JdbcClient jdbc;
    private final SettingsService settings;
    private final AuditService audit;
    public OrganizationController(JdbcClient jdbc, SettingsService settings, AuditService audit) { this.jdbc = jdbc; this.settings = settings; this.audit = audit; }

    @GetMapping("/organizations/current")
    @Transactional(readOnly = true)
    public Map<String, Object> current() {
        Map<String, Object> o = Rows.api(jdbc.sql("SELECT * FROM organization.organizations").query().singleRow());
        o.remove("tenantId");
        o.put("tenant", Rows.api(jdbc.sql("SELECT id, name, slug, plan, deployment_mode, locale, timezone, currency, status FROM platform.tenants").query().singleRow()));
        return o;
    }

    @PatchMapping("/organizations/current")
    @Transactional
    public Map<String, Object> update(@RequestBody Map<String, Object> body) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("tenant.admin");
        Set<String> allowed = Set.of("name", "legalName", "taxId", "website", "phone", "email", "addressLine1", "city", "state", "postalCode", "country", "fiscalYearStartMonth");
        Set<String> tenantAllowed = Set.of("locale", "timezone", "currency");
        for (String k : body.keySet()) if (!allowed.contains(k) && !tenantAllowed.contains(k)) throw ApiException.invalid(k, "is not a writable field");
        for (String k : allowed) if (body.containsKey(k)) {
            Object v = body.get(k);
            if (k.equals("name") && (v == null || v.toString().isBlank())) throw ApiException.invalid(k, "is required");
            jdbc.sql("UPDATE organization.organizations SET " + Rows.snake(k) + " = :v, updated_at = now(), updated_by = :u, version = version + 1")
                .param("v", k.equals("fiscalYearStartMonth") ? Integer.valueOf(v.toString()) : v == null ? null : v.toString()).param("u", p.userId()).update();
        }
        for (String k : tenantAllowed) if (body.containsKey(k)) {
            if (body.get(k) == null || body.get(k).toString().isBlank()) throw ApiException.invalid(k, "is required");
            if (k.equals("currency") && jdbc.sql("SELECT count(*) FROM organization.currencies WHERE code = :c").param("c", body.get(k).toString()).query(Long.class).single() == 0)
                throw ApiException.invalid(k, "is not a supported currency");
            jdbc.sql("UPDATE platform.tenants SET " + k + " = :v, updated_at = now()").param("v", body.get(k).toString()).update();
        }
        if (body.containsKey("name")) jdbc.sql("UPDATE platform.tenants SET name = :n").param("n", body.get("name").toString()).update();
        audit.record("organization.updated", "organization", p.tenantId(), null, body);
        return current();
    }

    @GetMapping("/settings")
    @Transactional(readOnly = true)
    public Map<String, Object> settings() { return settings.all(); }

    @PutMapping("/settings")
    @Transactional
    public Map<String, Object> putSettings(@RequestBody Map<String, Object> body) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("tenant.admin");
        Map<String, Object> before = settings.all();
        for (Map.Entry<String, Object> e : body.entrySet()) {
            Class<?> t = KNOWN.get(e.getKey());
            if (t == null) throw ApiException.invalid(e.getKey(), "is not a known setting");
            if (!t.isInstance(e.getValue())) throw ApiException.invalid(e.getKey(), "must be " + (t == Integer.class ? "a whole number" : t == Boolean.class ? "true or false" : "text"));
            if (t == Integer.class && ((Integer) e.getValue() < 1 || (Integer) e.getValue() > 8760)) throw ApiException.invalid(e.getKey(), "must be between 1 and 8760");
            if (e.getKey().equals("lead.assignment.mode") && !Set.of("ROUND_ROBIN", "MANUAL").contains(e.getValue())) throw ApiException.invalid(e.getKey(), "must be ROUND_ROBIN or MANUAL");
            validateSupportSetting(e.getKey(), e.getValue(), body);
            settings.put(e.getKey(), e.getValue(), p.userId());
        }
        audit.record("settings.updated", "settings", p.tenantId(), before, body);
        return settings.all();
    }

    @Configuration
    static class Entities {
        @Bean EntityDef branches() {
            return new EntityDef("branches", "organization.branches", "tenant").perms(null, "tenant.admin", "tenant.admin").sort("name ASC")
                .fields(Field.text("name").req().max(150).search().sort(), Field.text("code").max(20), Field.text("city").max(100).filter(),
                    Field.text("state").max(100), Field.text("country").max(100), Field.text("phone").max(40), Field.bool("active").filter());
        }
        @Bean EntityDef departments() {
            return new EntityDef("departments", "organization.departments", "tenant").perms(null, "tenant.admin", "tenant.admin").sort("name ASC")
                .fields(Field.text("name").req().max(150).search().sort(), Field.text("code").max(20), Field.bool("active").filter());
        }
    }

    /** Formats the SLA clock depends on are checked here, so a typo cannot silently turn every ticket's due date into a default. */
    private void validateSupportSetting(String key, Object v, Map<String, Object> all) {
        String s = v instanceof String x ? x : "";
        switch (key) {
            case "support.hours.start", "support.hours.end" -> {
                try { java.time.LocalTime.parse(s); } catch (RuntimeException ex) { throw ApiException.invalid(key, "must be a time such as 09:00"); }
                String start = String.valueOf(all.getOrDefault("support.hours.start", settings.getString("support.hours.start", "09:00")));
                String end = String.valueOf(all.getOrDefault("support.hours.end", settings.getString("support.hours.end", "18:00")));
                try {
                    if (!java.time.LocalTime.parse(end).isAfter(java.time.LocalTime.parse(start))) throw ApiException.invalid("support.hours.end", "must be after the start time");
                } catch (java.time.format.DateTimeParseException ignored) { /* the other key reports its own error */ }
            }
            case "support.hours.days" -> {
                if (!s.matches("^[1-7](,[1-7])*$") || java.util.Arrays.stream(s.split(",")).distinct().count() != s.split(",").length)
                    throw ApiException.invalid(key, "must list weekdays as numbers 1 (Monday) to 7 (Sunday), e.g. 1,2,3,4,5");
            }
            case "support.sla.pause_statuses" -> {
                if (!s.isEmpty() && !java.util.Arrays.stream(s.split(",")).allMatch(x -> Set.of("PENDING_CUSTOMER", "ON_HOLD").contains(x)))
                    throw ApiException.invalid(key, "may only contain PENDING_CUSTOMER and ON_HOLD");
            }
            case "support.assignment.mode" -> { if (!Set.of("AUTO", "MANUAL").contains(s)) throw ApiException.invalid(key, "must be AUTO or MANUAL"); }
            default -> { }
        }
    }
}
