package com.crmji.auth;

import com.crmji.audit.AuditService;
import com.crmji.identity.RoleCatalog;
import com.crmji.shared.Rows;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SaaS tenant provisioning (SRS 11.1): creates the tenant, its organization, default roles, the first administrator,
 * a default sales pipeline and lead sources. Callers must set TenantContext to the new tenant id before the call.
 */
@Service
public class ProvisioningService {
    private static final List<String> MODULES = List.of("leads", "accounts", "contacts", "opportunities", "activities", "documents", "analytics");
    private static final List<String> SOURCES = List.of("Website", "Referral", "Campaign", "Cold call", "Event", "Social media", "Walk-in", "Other");

    private final JdbcClient jdbc;
    private final AuditService audit;
    public ProvisioningService(JdbcClient jdbc, AuditService audit) { this.jdbc = jdbc; this.audit = audit; }

    public record Result(UUID tenantId, UUID userId, UUID subject) {}

    @Transactional
    public Result provision(UUID tenantId, String orgName, String slug, UUID subject, String adminEmail, String adminName) {
        jdbc.sql("INSERT INTO platform.tenants (id, name, slug) VALUES (:id, :n, :s)").param("id", tenantId).param("n", orgName).param("s", slug).update();
        for (String m : MODULES) jdbc.sql("INSERT INTO platform.tenant_modules (tenant_id, module) VALUES (:t, :m)").param("t", tenantId).param("m", m).update();
        jdbc.sql("INSERT INTO organization.organizations (tenant_id, name) VALUES (:t, :n)").param("t", tenantId).param("n", orgName).update();

        UUID adminRole = null;
        for (RoleCatalog.RoleDef r : RoleCatalog.DEFAULTS.values()) {
            UUID rid = UUID.randomUUID();
            jdbc.sql("INSERT INTO identity.roles (id, tenant_id, code, name, description, system) VALUES (:id, :t, :c, :n, :d, true)")
                .param("id", rid).param("t", tenantId).param("c", r.code()).param("n", r.name()).param("d", r.description()).update();
            for (String p : r.permissions())
                jdbc.sql("INSERT INTO identity.role_permissions (role_id, tenant_id, permission_code) VALUES (:r, :t, :p)")
                    .param("r", rid).param("t", tenantId).param("p", p).update();
            if (r.code().equals("ADMIN")) adminRole = rid;
        }
        UUID userId = UUID.randomUUID();
        jdbc.sql("INSERT INTO identity.users (id, tenant_id, idp_subject, email, full_name, status) VALUES (:id, :t, :s, :e, :n, 'ACTIVE')")
            .param("id", userId).param("t", tenantId).param("s", subject).param("e", adminEmail).param("n", adminName).update();
        jdbc.sql("INSERT INTO identity.user_roles (user_id, role_id, tenant_id) VALUES (:u, :r, :t)")
            .param("u", userId).param("r", adminRole).param("t", tenantId).update();

        for (String s : SOURCES) jdbc.sql("INSERT INTO sales.lead_sources (tenant_id, name) VALUES (:t, :n)").param("t", tenantId).param("n", s).update();

        UUID pipeline = UUID.randomUUID();
        jdbc.sql("INSERT INTO sales.pipelines (id, tenant_id, name, is_default) VALUES (:id, :t, 'Sales pipeline', true)").param("id", pipeline).param("t", tenantId).update();
        Object[][] stages = {{"Prospecting", 10, 7, "OPEN", "{}"}, {"Qualification", 25, 7, "OPEN", "{}"},
            {"Proposal", 50, 10, "OPEN", "{amount,expected_close_date}"}, {"Negotiation", 75, 10, "OPEN", "{amount,expected_close_date}"},
            {"Closed won", 100, null, "WON", "{amount}"}, {"Closed lost", 0, null, "LOST", "{}"}};
        for (int i = 0; i < stages.length; i++)
            jdbc.sql("""
                INSERT INTO sales.pipeline_stages (tenant_id, pipeline_id, name, position, probability, expected_days, stage_type, required_fields)
                VALUES (:t, :p, :n, :pos, :pr, :d, :ty, CAST(:rf AS text[]))""")
                .param("t", tenantId).param("p", pipeline).param("n", stages[i][0]).param("pos", i + 1).param("pr", stages[i][1])
                .param("d", stages[i][2]).param("ty", stages[i][3]).param("rf", stages[i][4]).update();

        // default quotation approval rules (SRS 13); tenants edit these under Settings
        UUID discountRule = UUID.randomUUID(), largeRule = UUID.randomUUID();
        jdbc.sql("INSERT INTO quotes.approval_rules (id, tenant_id, name, description, priority, min_discount_pct) VALUES (:id, :t, 'Discount of 15% or more', 'A sales manager must approve any quotation with a line discounted by 15% or more', 10, 15)")
            .param("id", discountRule).param("t", tenantId).update();
        jdbc.sql("INSERT INTO quotes.approval_rules (id, tenant_id, name, description, priority, min_total) VALUES (:id, :t, 'Large quotation', 'Quotations of 10,00,000 or more need a sales manager and then an administrator', 20, 1000000)")
            .param("id", largeRule).param("t", tenantId).update();
        Object[][] steps = {{discountRule, 1, "SALES_MANAGER"}, {largeRule, 1, "SALES_MANAGER"}, {largeRule, 2, "ADMIN"}};
        for (Object[] st : steps)
            jdbc.sql("INSERT INTO quotes.approval_rule_steps (tenant_id, rule_id, step_no, approver_role) VALUES (:t, :r, :n, :a)")
                .param("t", tenantId).param("r", st[0]).param("n", st[1]).param("a", st[2]).update();

        // helpdesk defaults (SRS 5.10): categories, a queue and an SLA policy per priority; tenants edit these under Settings
        for (String c : List.of("General", "Billing", "Technical", "Feature request"))
            jdbc.sql("INSERT INTO support.categories (tenant_id, name) VALUES (:t, :n)").param("t", tenantId).param("n", c).update();
        jdbc.sql("INSERT INTO support.queues (tenant_id, name) VALUES (:t, 'Support')").param("t", tenantId).update();
        Object[][] slas = {{"Urgent", "URGENT", 15, 240, false}, {"High", "HIGH", 60, 480, true}, {"Normal", "NORMAL", 240, 1440, true}, {"Low", "LOW", 480, 4320, true}};
        for (Object[] s : slas)
            jdbc.sql("INSERT INTO support.sla_policies (tenant_id, name, priority, response_minutes, resolution_minutes, business_hours_only) VALUES (:t, :n, :p, :r, :s, :b)")
                .param("t", tenantId).param("n", s[0]).param("p", s[1]).param("r", s[2]).param("s", s[3]).param("b", s[4]).update();

        // marketing: one starter template that carries the mandatory unsubscribe link
        jdbc.sql("INSERT INTO marketing.email_templates (tenant_id, name, subject, body) VALUES (:t, 'Introduction', 'Hello {{name}}', :b)")
            .param("t", tenantId).param("b", "Hello {{name}},\n\nThank you for your interest. We would like to tell you more about what we do for companies like {{company}}.\n\nIf you prefer not to hear from us, use the link below.\n{{unsubscribe_link}}").update();

        // tenant-configurable business rules (SRS 13): nothing here is hard-coded in code paths
        Map<String, Object> defaults = Map.of("lead.assignment.mode", "ROUND_ROBIN", "lead.followup.hours", 24, "lead.response.hours", 4,
            "alert.inactive.days", 30, "quote.approval.self_approval", false,
            "support.hours.start", "09:00", "support.hours.end", "18:00", "support.hours.days", "1,2,3,4,5",
            "support.sla.pause_statuses", "PENDING_CUSTOMER,ON_HOLD", "support.assignment.mode", "AUTO");
        defaults.forEach((k, v) -> jdbc.sql("INSERT INTO organization.settings (tenant_id, key, value) VALUES (:t, :k, CAST(:v AS jsonb))")
            .param("t", tenantId).param("k", k).param("v", Rows.json(v)).update());

        audit.write(tenantId, userId, adminEmail, "TENANT_PROVISIONED", "tenant", tenantId, "SUCCESS", null, null, Map.of("slug", slug));
        return new Result(tenantId, userId, subject);
    }
}
