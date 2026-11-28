package com.crmji.enterprise;

import com.crmji.shared.EntityDef;
import com.crmji.shared.TenantContext;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import static com.crmji.shared.Field.bool;
import static com.crmji.shared.Field.date;
import static com.crmji.shared.Field.decimal;
import static com.crmji.shared.Field.integer;
import static com.crmji.shared.Field.json;
import static com.crmji.shared.Field.tags;
import static com.crmji.shared.Field.text;
import static com.crmji.shared.Field.ts;
import static com.crmji.shared.Field.uuid;

/**
 * Enterprise CRM specification (sections 6, 18-23, 25): territories, partners, targets, orders, contracts, subscriptions, calendar, field visits,
 * document templates, saved reports, custom fields and automation rules. Plain resources are declarations served by the generic CRUD framework;
 * workflow steps (confirm an order, sign a contract, check in to a visit ...) live in {@link EnterpriseService}.
 */
@Configuration
public class EnterpriseEntities {
    private static final String OWNER_NAME = "(SELECT u.full_name FROM identity.users u WHERE u.id = t.owner_id) AS owner_name";
    private static final String ACCOUNT_NAME = "(SELECT a.name FROM sales.accounts a WHERE a.id = t.account_id) AS account_name";

    private final JdbcClient jdbc;
    public EnterpriseEntities(JdbcClient jdbc) { this.jdbc = jdbc; }

    /** Next gap-free number for this tenant and kind, e.g. SO-2026-00001. */
    private String number(String prefix, String kind) {
        int year = LocalDate.now().getYear();
        int n = jdbc.sql("""
            INSERT INTO sales.order_counters (tenant_id, year, kind, last_value) VALUES (:t, :y, :k, 1)
            ON CONFLICT (tenant_id, year, kind) DO UPDATE SET last_value = sales.order_counters.last_value + 1 RETURNING last_value""")
            .param("t", TenantContext.require()).param("y", year).param("k", kind).query(Integer.class).single();
        return String.format("%s-%d-%05d", prefix, year, n);
    }

    // ------------------------------------------------------------------ territories, partners, targets
    @Bean EntityDef territories() {
        return new EntityDef("territories", "sales.territories", "territory").events("territory").sort("name ASC")
            .fields(text("name").req().max(150).search().sort(), text("kind").in("COUNTRY", "STATE", "CITY", "CUSTOM").filter(), uuid("parent_id").filter(), uuid("manager_id").filter(),
                tags("cities"), tags("states"), decimal("revenue_target"), bool("active").filter(), text("description").max(1000))
            .extra("(SELECT u.full_name FROM identity.users u WHERE u.id = t.manager_id) AS manager_name")
            .extra("(SELECT p.name FROM sales.territories p WHERE p.id = t.parent_id) AS parent_name")
            .extra("(SELECT count(*) FROM sales.accounts a WHERE a.territory_id = t.id) AS account_count")
            .extra("(SELECT COALESCE(sum(o.amount), 0) FROM sales.opportunities o JOIN sales.accounts a ON a.id = o.account_id AND a.tenant_id = o.tenant_id "
                + "WHERE a.territory_id = t.id AND o.status = 'WON') AS won_revenue");
    }

    @Bean EntityDef partners() {
        return new EntityDef("partners", "sales.partners", "partner").events("partner").sort("name ASC")
            .fields(text("name").req().max(200).search().sort(), text("kind").in("DEALER", "DISTRIBUTOR", "RESELLER", "REFERRAL").filter(),
                text("status").in("PROSPECT", "ONBOARDING", "VERIFIED", "ACTIVE", "SUSPENDED", "TERMINATED").filter(), text("tier").max(40), uuid("parent_partner_id").filter(),
                uuid("territory_id").filter(), uuid("account_id"), text("contact_name").max(200), text("email").email().max(254).search(), text("phone").max(40),
                text("tax_id").max(60), decimal("commission_pct"), decimal("sales_target"), ts("verified_at").sys(), text("notes").max(4000))
            .extra("(SELECT t2.name FROM sales.territories t2 WHERE t2.id = t.territory_id) AS territory_name")
            .extra("(SELECT count(*) FROM sales.deal_registrations d WHERE d.partner_id = t.id AND d.status = 'APPROVED') AS registered_deals");
    }

    @Bean EntityDef dealRegistrations() {
        return new EntityDef("deal-registrations", "sales.deal_registrations", "partner").events("deal_registration")
            .fields(uuid("partner_id").req().imm().filter(), uuid("opportunity_id").req().imm().filter(), text("status").sys().filter(), date("protected_until").sys(),
                text("decision_reason").sys(), decimal("expected_value"))
            .extra("(SELECT p.name FROM sales.partners p WHERE p.id = t.partner_id) AS partner_name")
            .extra("(SELECT o.name FROM sales.opportunities o WHERE o.id = t.opportunity_id) AS opportunity_name");
    }

    @Bean EntityDef salesTargets() {
        return new EntityDef("sales-targets", "sales.sales_targets", "target").events("sales_target").sort("period_start DESC, created_at DESC")
            .fields(text("scope").req().imm().in("USER", "TEAM", "TERRITORY", "PARTNER").filter(), uuid("user_id").filter(), uuid("territory_id").filter(), uuid("partner_id").filter(),
                text("label").max(150), text("metric").in("REVENUE", "QUANTITY", "CONVERSION").filter(), text("period").req().in("MONTH", "QUARTER", "YEAR").filter(),
                date("period_start").req().sort().filter(), date("period_end").req(), decimal("target_value").req(), text("currency").max(3))
            .extra("(SELECT u.full_name FROM identity.users u WHERE u.id = t.user_id) AS user_name")
            .extra("(SELECT x.name FROM sales.territories x WHERE x.id = t.territory_id) AS territory_name")
            .extra("(SELECT x.name FROM sales.partners x WHERE x.id = t.partner_id) AS partner_name")
            .extra("""
                (CASE t.metric
                  WHEN 'REVENUE' THEN (SELECT COALESCE(sum(o.amount), 0) FROM sales.opportunities o WHERE o.status = 'WON' AND o.closed_at::date BETWEEN t.period_start AND t.period_end
                      AND (t.scope = 'TEAM'
                        OR (t.scope = 'USER' AND o.owner_id = t.user_id)
                        OR (t.scope = 'TERRITORY' AND EXISTS (SELECT 1 FROM sales.accounts a WHERE a.id = o.account_id AND a.territory_id = t.territory_id))
                        OR (t.scope = 'PARTNER' AND EXISTS (SELECT 1 FROM sales.deal_registrations d WHERE d.opportunity_id = o.id AND d.partner_id = t.partner_id AND d.status = 'APPROVED'))))
                  WHEN 'QUANTITY' THEN (SELECT count(*) FROM sales.opportunities o WHERE o.status = 'WON' AND o.closed_at::date BETWEEN t.period_start AND t.period_end
                      AND (t.scope = 'TEAM' OR (t.scope = 'USER' AND o.owner_id = t.user_id)
                        OR (t.scope = 'TERRITORY' AND EXISTS (SELECT 1 FROM sales.accounts a WHERE a.id = o.account_id AND a.territory_id = t.territory_id))
                        OR (t.scope = 'PARTNER' AND EXISTS (SELECT 1 FROM sales.deal_registrations d WHERE d.opportunity_id = o.id AND d.partner_id = t.partner_id AND d.status = 'APPROVED'))))
                  ELSE (SELECT CASE WHEN count(*) = 0 THEN 0 ELSE round(100.0 * count(*) FILTER (WHERE o.status = 'WON') / count(*), 2) END FROM sales.opportunities o
                      WHERE o.status IN ('WON','LOST') AND o.closed_at::date BETWEEN t.period_start AND t.period_end
                      AND (t.scope = 'TEAM' OR (t.scope = 'USER' AND o.owner_id = t.user_id)))
                END) AS achieved""");
    }

    // ------------------------------------------------------------------ orders, contracts, subscriptions
    @Bean EntityDef salesOrders() {
        return new EntityDef("sales-orders", "sales.sales_orders", "order").events("sales_order").owner("owner_id").sort("created_at DESC")
            .hook(new EntityDef.Hook() {
                @Override public void beforeCreate(Map<String, Object> v) { v.put("number", number("SO", "ORDER")); }
                @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) {
                    if (Set.of("CANCELLED", "FULFILLED").contains(existing.get("status"))) throw com.crmji.shared.ApiException.conflict("INVALID_STATE", "A " + existing.get("status") + " order cannot be amended");
                }
            })
            .fields(text("number").sys().search().sort(), text("status").sys().filter(), uuid("account_id").req().imm().filter(), uuid("opportunity_id").filter(), uuid("quotation_id").imm(),
                uuid("owner_id").filter(), text("currency").max(3), decimal("total").sort(), date("order_date").sort(), date("delivery_date"), text("delivery_status").max(60),
                text("cancel_reason").sys(), text("notes").max(4000), ts("confirmed_at").sys(), ts("cancelled_at").sys(), text("erp_reference").max(100))
            .extra(OWNER_NAME).extra(ACCOUNT_NAME);
    }

    @Bean EntityDef contracts() {
        return new EntityDef("contracts", "sales.contracts", "contract").events("contract").owner("owner_id").sort("created_at DESC")
            .hook(new EntityDef.Hook() {
                @Override public void beforeCreate(Map<String, Object> v) { v.put("number", number("CT", "CONTRACT")); }
                @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) {
                    Object st = existing.get("status");
                    if (Set.of("EXPIRED", "TERMINATED", "RENEWED").contains(st)) throw com.crmji.shared.ApiException.conflict("INVALID_STATE", "A " + st + " contract cannot be amended");
                    // amending the commercial terms of a signed contract creates a new contract version (the audit trail keeps the old values)
                    if (Set.of("SIGNED", "ACTIVE").contains(st) && ch.keySet().stream().anyMatch(k -> Set.of("value", "terms", "start_date", "end_date").contains(k)))
                        ch.put("contract_version", ((Number) existing.get("contract_version")).intValue() + 1);
                }
            })
            .fields(text("number").sys().search().sort(), text("title").req().max(300).search().sort(), text("status").sys().filter(), uuid("account_id").req().imm().filter(),
                uuid("opportunity_id"), uuid("owner_id").filter(), date("start_date").sort(), date("end_date").sort().filter(), decimal("value").sort(), text("currency").max(3),
                bool("auto_renew"), integer("renewal_notice_days"), integer("contract_version").sys(), ts("signed_at").sys(), text("signed_by").sys(), text("signature_ref").sys(),
                uuid("renewed_from").sys(), uuid("document_id"), text("terms").max(20000), ts("notice_sent_at").sys())
            .extra(OWNER_NAME).extra(ACCOUNT_NAME);
    }

    @Bean EntityDef subscriptions() {
        return new EntityDef("subscriptions", "sales.subscriptions", "subscription").events("subscription").owner("owner_id").sort("created_at DESC")
            .hook(new EntityDef.Hook() {
                @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) {
                    if ("CANCELLED".equals(existing.get("status"))) throw com.crmji.shared.ApiException.conflict("INVALID_STATE", "A cancelled subscription cannot be changed");
                    if (ch.get("amount") instanceof java.math.BigDecimal a && existing.get("amount") instanceof java.math.BigDecimal old && a.compareTo(old) != 0) ch.put("previous_amount", old);  // upgrade / downgrade tracking
                }
            })
            .fields(uuid("account_id").req().imm().filter(), uuid("product_id"), text("plan").req().max(150).search().sort(),
                text("status").in("TRIAL", "ACTIVE", "PAST_DUE", "EXPIRED").filter(), text("billing_period").in("MONTHLY", "QUARTERLY", "YEARLY").filter(),
                decimal("amount").req().sort(), text("currency").max(3), date("start_date"), date("end_date"), date("renewal_date").sort().filter(), bool("auto_renew"), uuid("owner_id").filter(),
                uuid("contract_id"), decimal("previous_amount").sys(), text("cancel_reason").sys(), ts("cancelled_at").sys(), uuid("renewal_opportunity_id").sys())
            .extra(OWNER_NAME).extra(ACCOUNT_NAME)
            .extra("""
                (CASE t.billing_period WHEN 'MONTHLY' THEN t.amount WHEN 'QUARTERLY' THEN round(t.amount / 3, 2) ELSE round(t.amount / 12, 2) END) AS mrr""");
    }

    // ------------------------------------------------------------------ calendar and field visits
    @Bean EntityDef calendarEvents() {
        return new EntityDef("calendar-events", "sales.calendar_events", "calendar").events("calendar_event").owner("owner_id").sort("starts_at ASC")
            .fields(text("title").req().max(300).search().sort(), text("kind").in("MEETING", "CALL", "DEMO", "APPOINTMENT", "VISIT", "OTHER").filter(), ts("starts_at").req().sort().filter(),
                ts("ends_at").req(), bool("all_day"), text("location").max(300), text("meeting_url").max(500), text("recording_url").max(500), text("minutes").max(20000),
                text("recurrence").in("DAILY", "WEEKLY", "MONTHLY"), date("recurrence_until"), bool("shared"), uuid("owner_id").filter(), json("attendee_ids"),
                uuid("lead_id"), uuid("account_id").filter(), uuid("contact_id"), uuid("opportunity_id").filter(), text("status").in("SCHEDULED", "COMPLETED", "CANCELLED").filter())
            .filter("upcoming", "t.starts_at >= now() AND t.status = 'SCHEDULED'")
            .filter("today", "t.starts_at >= date_trunc('day', now()) AND t.starts_at < date_trunc('day', now()) + interval '1 day'")
            .extra(OWNER_NAME).extra(ACCOUNT_NAME);
    }

    @Bean EntityDef visits() {
        return new EntityDef("visits", "sales.visits", "visit").events("visit").owner("owner_id").sort("planned_for DESC, route_order ASC NULLS LAST")
            .fields(uuid("account_id").req().imm().filter(), uuid("contact_id"), uuid("owner_id").filter(), date("planned_for").sort().filter(),
                text("status").sys().filter(), text("purpose").max(500), text("notes").max(4000), text("outcome").max(2000), ts("check_in_at").sys(), decimal("check_in_lat").sys(),
                decimal("check_in_lng").sys(), ts("check_out_at").sys(), decimal("check_out_lat").sys(), decimal("check_out_lng").sys(), integer("route_order"),
                decimal("travel_expense"), text("currency").max(3), json("photo_document_ids"), bool("verified").sys(), uuid("verified_by").sys(), uuid("offline_op_id").imm())
            .extra(OWNER_NAME).extra(ACCOUNT_NAME);
    }

    // ------------------------------------------------------------------ templates, reports, custom fields, automation rules
    @Bean EntityDef documentTemplates() {
        return new EntityDef("document-templates", "documents.templates", "template").events("document_template").sort("name ASC")
            .fields(text("name").req().max(200).search().sort(), text("kind").in("QUOTATION", "PROPOSAL", "CONTRACT", "AGREEMENT", "LETTER", "MINUTES", "REPORT", "EMAIL", "OTHER").filter(),
                text("entity_type").in("lead", "account", "contact", "opportunity", "quotation", "ticket", "contract", "order").filter(), text("body").req().max(100000),
                bool("active").filter(), integer("template_version").sys());
    }

    @Bean EntityDef savedReports() {
        return new EntityDef("saved-reports", "reporting.saved_reports", "report").perms("report.read", "report.write", "report.write").sort("name ASC")
            .hook(new EntityDef.Hook() { @Override public void beforeCreate(Map<String, Object> v) { v.putIfAbsent("owner_id", com.crmji.security.CrmPrincipal.require().userId()); } })
            .fields(text("name").req().max(150).search().sort(), text("module").req().imm().in("leads", "accounts", "contacts", "opportunities", "tasks", "contracts", "orders", "subscriptions", "visits").filter(),
                json("definition"), text("chart").in("TABLE", "BAR", "LINE", "PIE", "FUNNEL", "KPI"), bool("shared").filter(), bool("pinned").filter(), uuid("owner_id").filter())
            .extra(OWNER_NAME);
    }

    @Bean EntityDef customFields() {
        return new EntityDef("custom-fields", "automation.custom_fields", "customfield").perms(null, "customfield.write", "customfield.write").sort("entity ASC, key ASC")
            .fields(text("entity").req().imm().in("leads", "accounts", "contacts", "opportunities").filter(), text("key").req().imm().max(41), text("label").req().max(150),
                text("type").req().imm().in("TEXT", "NUMBER", "DATE", "BOOLEAN", "SELECT"), tags("options"), bool("required"), bool("active").filter());
    }

    @Bean EntityDef automationRules() {
        return new EntityDef("automation-rules", "automation.rules", "automation").events("automation_rule").sort("name ASC")
            .fields(text("name").req().max(150).search().sort(), text("description").max(1000), bool("active").filter(), text("trigger_event").req().max(100).filter(),
                json("conditions"), text("action").req().in("CREATE_TASK", "NOTIFY", "ADD_TAG", "ASSIGN_OWNER").filter(), json("action_config"), integer("rule_version").sys(), integer("runs").sys())
            .hook(new EntityDef.Hook() {
                @Override public void beforeCreate(Map<String, Object> v) {
                    AutomationService.validate((String) v.get("trigger_event"), (String) v.get("action"), AutomationService.tree(v.get("conditions")), AutomationService.tree(v.get("action_config")));
                }
                @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> changes) {
                    java.util.function.Function<String, Object> merged = k -> changes.containsKey(k) ? changes.get(k) : existing.get(k);
                    AutomationService.validate((String) merged.apply("trigger_event"), (String) merged.apply("action"), AutomationService.tree(merged.apply("conditions")), AutomationService.tree(merged.apply("action_config")));
                    if (changes.keySet().stream().anyMatch(k -> Set.of("trigger_event", "conditions", "action", "action_config").contains(k)))
                        changes.put("rule_version", ((Number) existing.get("rule_version")).intValue() + 1);
                }
            });
    }
}
