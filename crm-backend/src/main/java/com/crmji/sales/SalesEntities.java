package com.crmji.sales;

import com.crmji.shared.EntityDef;
import com.crmji.shared.Field;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static com.crmji.shared.Field.bool;
import static com.crmji.shared.Field.date;
import static com.crmji.shared.Field.decimal;
import static com.crmji.shared.Field.integer;
import static com.crmji.shared.Field.json;
import static com.crmji.shared.Field.tags;
import static com.crmji.shared.Field.text;
import static com.crmji.shared.Field.ts;
import static com.crmji.shared.Field.uuid;

/** Declarative resource definitions for the core CRM entities. Each one becomes a full REST resource under /api/v1/{resource}. */
@Configuration
public class SalesEntities {
    private static final String OWNER_NAME = "(SELECT u.full_name FROM identity.users u WHERE u.id = t.owner_id) AS owner_name";

    private static Field[] address() {
        return new Field[] {text("address_line1").max(200), text("city").max(100).filter().search(), text("state").max(100), text("postal_code").max(20), text("country").max(100)};
    }

    @Bean EntityDef leads(LeadHook hook) {
        return new EntityDef("leads", "sales.leads", "lead").events("lead").owner("owner_id").ownerOptional().hook(hook)
            .fields(text("name").req().max(200).search().sort(), text("company").max(200).search().sort().filter(), text("email").email().max(254).search(),
                text("phone").max(40).search(), text("job_title").max(150), uuid("source_id").filter(), uuid("campaign_id").filter(), uuid("owner_id").filter(), uuid("territory_id").filter(),
                text("status").sys().filter().sort(), text("rating").in("HOT", "WARM", "COLD").filter(), integer("score").sys().sort(),
                decimal("estimated_value").sort(), text("currency").max(3), text("requirements").max(4000),
                bool("consent_marketing"), ts("consent_at").sys(), text("disqualify_reason").sys(), uuid("duplicate_of").sys(),
                ts("first_contact_at").sys(), ts("response_due_at").sys(), uuid("converted_account_id").sys(),
                uuid("converted_contact_id").sys(), uuid("converted_opportunity_id").sys(), tags("tags"), json("custom"))
            .extra(OWNER_NAME).extra("(SELECT s.name FROM sales.lead_sources s WHERE s.id = t.source_id) AS source_name")
            .extra("(SELECT c.name FROM marketing.campaigns c WHERE c.id = t.campaign_id) AS campaign_name")
            .filter("unassigned", "t.owner_id IS NULL").filter("duplicates", "t.duplicate_of IS NOT NULL");
    }

    @Bean EntityDef accounts(org.springframework.jdbc.core.simple.JdbcClient jdbc) {
        return new EntityDef("accounts", "sales.accounts", "account").events("account").owner("owner_id")
            .hook(new EntityDef.Hook() {
                /** Territory-based allocation (SRS 20): an account without a territory gets the first active territory whose cities or states list matches. */
                @Override public void beforeCreate(Map<String, Object> v) {
                    if (v.get("territory_id") != null) return;
                    String city = (String) v.get("city"), state = (String) v.get("state");
                    if (city == null && state == null) return;
                    jdbc.sql("""
                        SELECT id FROM sales.territories WHERE active AND ((CAST(:c AS text) IS NOT NULL AND EXISTS (SELECT 1 FROM unnest(cities) x WHERE lower(x) = lower(CAST(:c AS text))))
                          OR (CAST(:s AS text) IS NOT NULL AND EXISTS (SELECT 1 FROM unnest(states) x WHERE lower(x) = lower(CAST(:s AS text)))))
                        ORDER BY (CASE WHEN CAST(:c AS text) IS NOT NULL AND EXISTS (SELECT 1 FROM unnest(cities) x WHERE lower(x) = lower(CAST(:c AS text))) THEN 0 ELSE 1 END), name LIMIT 1""")
                        .param("c", city).param("s", state).query(java.util.UUID.class).optional().ifPresent(t -> v.put("territory_id", t));
                }
            })
            .fields(text("name").req().max(200).search().sort(), text("type").in("PROSPECT", "CUSTOMER", "PARTNER", "OTHER").filter(),
                text("status").in("ACTIVE", "INACTIVE").filter(), text("industry").max(100).filter().search(), text("website").max(200),
                text("phone").max(40).search(), text("email").email().max(254).search(), integer("employees"), decimal("annual_revenue"),
                uuid("parent_account_id").filter(), uuid("owner_id").filter(), uuid("territory_id").filter(), integer("health_score"))
            .fields(address()).fields(tags("tags"), text("notes").max(4000), ts("last_activity_at").sys(), json("custom"))
            .extra(OWNER_NAME);
    }

    @Bean EntityDef contacts(ContactHook hook) {
        return new EntityDef("contacts", "sales.contacts", "contact").events("contact").owner("owner_id").hook(hook)
            .fields(text("first_name").max(100).search(), text("last_name").req().max(100).search().sort(), text("email").email().max(254).search(),
                text("phone").max(40).search(), text("mobile").max(40).search(), text("job_title").max(150), uuid("account_id").filter(),
                uuid("owner_id").filter(), bool("consent_email"), bool("consent_phone"), ts("consent_at").sys(), bool("opt_out").filter())
            .fields(address()).fields(tags("tags"), text("notes").max(4000), json("custom"))
            .extra(OWNER_NAME).extra("(SELECT a.name FROM sales.accounts a WHERE a.id = t.account_id) AS account_name");
    }

    @Bean EntityDef opportunities(OpportunityHook hook) {
        return new EntityDef("opportunities", "sales.opportunities", "opportunity").events("opportunity").owner("owner_id").hook(hook)
            .fields(text("name").req().max(200).search().sort(), uuid("account_id").req().filter(), uuid("primary_contact_id"),
                uuid("pipeline_id").imm().filter(), uuid("stage_id").imm().filter(), decimal("amount").sort(), text("currency").max(3),
                date("expected_close_date").sort().filter(), integer("probability").sys().sort(),
                text("forecast_category").in("PIPELINE", "BEST_CASE", "COMMIT", "OMITTED").filter(), text("status").sys().filter(),
                uuid("owner_id").filter(), uuid("source_id"), uuid("lead_id").sys(), text("competitor").max(200),
                text("win_reason").sys(), text("lost_reason").sys(), ts("closed_at").sys(), text("next_action").max(300),
                date("next_action_date"), text("description").max(4000), json("custom"))
            .extra(OWNER_NAME).extra("(SELECT a.name FROM sales.accounts a WHERE a.id = t.account_id) AS account_name")
            .extra("(SELECT s.name FROM sales.pipeline_stages s WHERE s.id = t.stage_id) AS stage_name")
            .filter("closingSoon", "t.status = 'OPEN' AND t.expected_close_date <= current_date + 30");
    }

    private static Field[] activityFields(boolean typed) {
        Field type = text("type").req().imm().in("TASK", "CALL", "MEETING", "NOTE", "REMINDER", "EMAIL").filter();
        return new Field[] {type, text("subject").req().max(300).search().sort(), text("description").max(4000),
            text("status").in("OPEN", "COMPLETED", "CANCELLED").filter(), text("priority").in("LOW", "NORMAL", "HIGH", "URGENT").filter(),
            ts("due_at").sort(), ts("completed_at").sys(), uuid("owner_id").filter(), integer("duration_min"), text("location").max(200),
            text("outcome").max(1000), text("recurrence").max(100), uuid("lead_id").filter(), uuid("account_id").filter(),
            uuid("contact_id").filter(), uuid("opportunity_id").filter(), uuid("ticket_id").filter()};
    }
    private static EntityDef activityBase(EntityDef d) {
        return d.owner("owner_id").sort("due_at ASC NULLS LAST, created_at DESC").fields(activityFields(true))
            .extra(OWNER_NAME)
            .filter("overdue", "t.status = 'OPEN' AND t.due_at < now()")
            .filter("dueToday", "t.status = 'OPEN' AND t.due_at >= date_trunc('day', now()) AND t.due_at < date_trunc('day', now()) + interval '1 day'");
    }
    @Bean EntityDef activities(ActivityHook hook) { return activityBase(new EntityDef("activities", "sales.activities", "activity").events("activity").hook(hook)); }
    @Bean EntityDef tasks(ActivityHook hook) {
        return activityBase(new EntityDef("tasks", "sales.activities", "activity").events("task").hook(hook)).where("t.type = 'TASK'").fixed("type", "TASK");
    }

    @Bean EntityDef leadSources() {
        return new EntityDef("lead-sources", "sales.lead_sources", "lead").perms(null, "tenant.admin", "tenant.admin").sort("name ASC")
            .fields(text("name").req().max(100).sort(), Field.bool("active").filter());
    }
}
