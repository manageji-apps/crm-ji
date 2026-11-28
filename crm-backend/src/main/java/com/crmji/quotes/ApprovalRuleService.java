package com.crmji.quotes;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import com.crmji.shared.TenantContext;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tenant-configurable quotation approval rules (SRS 13). A rule has optional conditions (minimum total, minimum line discount,
 * currency) that must ALL hold, and an ordered list of approver roles. Changing rules never affects approvals already in flight:
 * each submission snapshots its steps.
 */
@Service
public class ApprovalRuleService {
    public record RuleIn(String name, String description, Boolean active, Integer priority, String currency,
                         BigDecimal minTotal, BigDecimal minDiscountPct, List<String> steps, Integer version) {}

    private final JdbcClient jdbc;
    private final AuditService audit;
    public ApprovalRuleService(JdbcClient jdbc, AuditService audit) { this.jdbc = jdbc; this.audit = audit; }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        CrmPrincipal p = CrmPrincipal.require();
        if (!p.has("approval.configure") && !p.has("quote.read") && !p.has("quote.approve"))
            throw new org.springframework.security.access.AccessDeniedException("Missing permission approval.configure");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("SELECT * FROM quotes.approval_rules ORDER BY priority, name").query().listOfRows()) out.add(withSteps(r));
        return out;
    }

    @Transactional
    public Map<String, Object> create(RuleIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("approval.configure");
        validate(in, true);
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("""
                INSERT INTO quotes.approval_rules (id, tenant_id, name, description, active, priority, currency, min_total, min_discount_pct, created_by, updated_by)
                VALUES (:id, :t, :n, :d, :a, :p, :c, :mt, :md, :me, :me)""")
                .param("id", id).param("t", TenantContext.require()).param("n", in.name().trim()).param("d", blank(in.description()))
                .param("a", in.active() == null || in.active()).param("p", in.priority() == null ? 100 : in.priority())
                .param("c", in.currency() == null || in.currency().isBlank() ? null : in.currency().trim().toUpperCase()).param("mt", in.minTotal()).param("md", in.minDiscountPct())
                .param("me", p.userId()).update();
        } catch (org.springframework.dao.DuplicateKeyException e) { throw ApiException.conflict("DUPLICATE", "A rule with this name already exists"); }
        writeSteps(id, in.steps());
        Map<String, Object> created = withSteps(row(id));
        audit.record("approval-rule.created", "approval_rule", id, null, created);
        return created;
    }

    @Transactional
    public Map<String, Object> update(UUID id, RuleIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("approval.configure");
        Map<String, Object> cur = jdbc.sql("SELECT * FROM quotes.approval_rules WHERE id = :id FOR UPDATE").param("id", id).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.notFound("Approval rule"));
        if (in.version() == null) throw ApiException.invalid("version", "is required");
        if (in.version() != ((Number) cur.get("version")).intValue()) throw ApiException.conflict("VERSION_CONFLICT", "The record was changed by someone else. Reload it and try again.");
        validate(in, true);
        Map<String, Object> before = withSteps(cur);
        try {
            jdbc.sql("""
                UPDATE quotes.approval_rules SET name = :n, description = :d, active = :a, priority = :p, currency = :c, min_total = :mt, min_discount_pct = :md,
                  version = version + 1, updated_at = now(), updated_by = :me WHERE id = :id""")
                .param("n", in.name().trim()).param("d", blank(in.description())).param("a", in.active() == null || in.active())
                .param("p", in.priority() == null ? 100 : in.priority())
                .param("c", in.currency() == null || in.currency().isBlank() ? null : in.currency().trim().toUpperCase()).param("mt", in.minTotal()).param("md", in.minDiscountPct())
                .param("me", p.userId()).param("id", id).update();
        } catch (org.springframework.dao.DuplicateKeyException e) { throw ApiException.conflict("DUPLICATE", "A rule with this name already exists"); }
        jdbc.sql("DELETE FROM quotes.approval_rule_steps WHERE rule_id = :r").param("r", id).update();
        writeSteps(id, in.steps());
        Map<String, Object> after = withSteps(row(id));
        audit.record("approval-rule.updated", "approval_rule", id, before, after);
        return after;
    }

    @Transactional
    public void delete(UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("approval.configure");
        Map<String, Object> cur = jdbc.sql("SELECT * FROM quotes.approval_rules WHERE id = :id FOR UPDATE").param("id", id).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.notFound("Approval rule"));
        Map<String, Object> before = withSteps(cur);
        jdbc.sql("DELETE FROM quotes.approval_rules WHERE id = :id").param("id", id).update();
        audit.record("approval-rule.deleted", "approval_rule", id, before, null);
    }

    private void validate(RuleIn in, boolean steps) {
        if (in.name() == null || in.name().isBlank()) throw ApiException.invalid("name", "is required");
        if (in.name().length() > 120) throw ApiException.invalid("name", "must be at most 120 characters");
        if (in.priority() != null && (in.priority() < 1 || in.priority() > 1000)) throw ApiException.invalid("priority", "must be between 1 and 1000");
        if (in.minTotal() != null && (in.minTotal().signum() < 0 || in.minTotal().compareTo(QuotationService.MAX_AMOUNT) > 0)) throw ApiException.invalid("minTotal", "is out of range");
        if (in.minDiscountPct() != null && (in.minDiscountPct().signum() < 0 || in.minDiscountPct().compareTo(QuotationService.HUNDRED) > 0)) throw ApiException.invalid("minDiscountPct", "must be between 0 and 100");
        if (in.currency() != null && !in.currency().isBlank() && !in.currency().trim().matches("[A-Za-z]{3}")) throw ApiException.invalid("currency", "must be a 3-letter code");
        List<String> st = in.steps();
        if (st == null || st.isEmpty()) throw ApiException.invalid("steps", "at least one approver role is required");
        if (st.size() > 5) throw ApiException.invalid("steps", "at most 5 approval steps are allowed");
        if (st.stream().distinct().count() != st.size()) throw ApiException.invalid("steps", "a role can appear only once in a rule");
        for (String role : st) {
            long n = jdbc.sql("SELECT count(*) FROM identity.roles WHERE code = :c").param("c", role == null ? "" : role).query(Long.class).single();
            if (n == 0) throw ApiException.invalid("steps", "unknown role " + role);
        }
    }

    private void writeSteps(UUID rule, List<String> roles) {
        for (int i = 0; i < roles.size(); i++)
            jdbc.sql("INSERT INTO quotes.approval_rule_steps (tenant_id, rule_id, step_no, approver_role) VALUES (:t, :r, :n, :a)")
                .param("t", TenantContext.require()).param("r", rule).param("n", i + 1).param("a", roles.get(i)).update();
    }

    private Map<String, Object> row(UUID id) { return jdbc.sql("SELECT * FROM quotes.approval_rules WHERE id = :id").param("id", id).query().singleRow(); }

    private Map<String, Object> withSteps(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>(Rows.api(r));
        m.put("steps", jdbc.sql("SELECT approver_role FROM quotes.approval_rule_steps WHERE rule_id = :r ORDER BY step_no").param("r", r.get("id")).query(String.class).list());
        return m;
    }
    private static String blank(String s) { return s == null || s.isBlank() ? null : s.trim(); }
}
