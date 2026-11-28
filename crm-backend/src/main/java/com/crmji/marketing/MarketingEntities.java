package com.crmji.marketing;

import com.crmji.shared.ApiException;
import com.crmji.shared.EntityDef;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import static com.crmji.shared.Field.bool;
import static com.crmji.shared.Field.date;
import static com.crmji.shared.Field.decimal;
import static com.crmji.shared.Field.json;
import static com.crmji.shared.Field.text;
import static com.crmji.shared.Field.uuid;

/** Marketing resources (SRS 5.9) served by the generic CRUD framework; members, sending, forms and reports are in {@link MarketingService}. */
@Configuration
public class MarketingEntities {
    static final Set<String> CRITERIA = Set.of("status", "rating", "minScore", "sourceId", "ownerId", "city", "tag");

    /** Campaigns: a campaign that has run or been stopped is not re-opened, and an ACTIVE e-mail campaign needs a template. */
    static class CampaignHook implements EntityDef.Hook {
        private final JdbcClient jdbc;
        CampaignHook(JdbcClient jdbc) { this.jdbc = jdbc; }
        @Override public void beforeCreate(Map<String, Object> v) {
            if (!"DRAFT".equals(v.getOrDefault("status", "DRAFT"))) throw ApiException.invalid("status", "A new campaign starts as a draft");
            v.put("status", "DRAFT");
        }
        @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) {
            String from = (String) existing.get("status"), to = (String) ch.getOrDefault("status", from);
            if (!from.equals(to)) {
                boolean ok = switch (from) { case "DRAFT" -> Set.of("ACTIVE", "CANCELLED").contains(to); case "ACTIVE" -> Set.of("COMPLETED", "CANCELLED").contains(to); default -> false; };
                if (!ok) throw ApiException.conflict("BAD_TRANSITION", "A " + from.toLowerCase() + " campaign cannot become " + to.toLowerCase());
            }
            if (("COMPLETED".equals(from) || "CANCELLED".equals(from)) && !ch.isEmpty())
                throw ApiException.conflict("CAMPAIGN_CLOSED", "A " + from.toLowerCase() + " campaign can no longer be changed");
            Object start = ch.getOrDefault("start_date", existing.get("start_date")), end = ch.getOrDefault("end_date", existing.get("end_date"));
            if (start != null && end != null && java.time.LocalDate.parse(end.toString()).isBefore(java.time.LocalDate.parse(start.toString())))
                throw ApiException.invalid("endDate", "must not be before the start date");
            if ("ACTIVE".equals(to) && !from.equals(to) && "EMAIL".equals(ch.getOrDefault("channel", existing.get("channel")))
                && ch.getOrDefault("template_id", existing.get("template_id")) == null)
                throw ApiException.invalid("templateId", "An e-mail campaign needs a template before it can start");
        }
    }

    /** Segment criteria are a small closed set so that they can be turned into a safe, parameterised query. */
    static class SegmentHook implements EntityDef.Hook {
        @Override public void beforeCreate(Map<String, Object> v) { check(v); }
        @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) { if (ch.containsKey("criteria")) { Map<String, Object> m = new java.util.HashMap<>(ch); m.put("entity", existing.get("entity")); check(m); } }
        private static void check(Map<String, Object> v) {
            if (!(v.get("criteria") instanceof Map<?, ?> c)) return;
            for (Object k : c.keySet()) if (!CRITERIA.contains(String.valueOf(k))) throw ApiException.invalid("criteria", "Unknown criterion '" + k + "'. Allowed: " + String.join(", ", CRITERIA.stream().sorted().toList()));
            if ("CONTACT".equals(v.get("entity"))) for (Object k : c.keySet()) if (!Set.of("city", "tag", "ownerId").contains(String.valueOf(k))) throw ApiException.invalid("criteria", "'" + k + "' applies to leads only; contact segments use city, tag and ownerId");
            if ("LEAD".equals(v.get("entity")) && c.containsKey("city")) throw ApiException.invalid("criteria", "'city' applies to contacts only");
            if (c.get("minScore") != null && !(c.get("minScore") instanceof Number n && n.intValue() >= 0 && n.intValue() <= 100)) throw ApiException.invalid("criteria", "minScore must be a number from 0 to 100");
            for (String k : new String[] {"sourceId", "ownerId"})
                if (c.get(k) != null) try { java.util.UUID.fromString(c.get(k).toString()); } catch (IllegalArgumentException e) { throw ApiException.invalid("criteria", k + " must be an id"); }
        }
    }

    @Bean EntityDef campaigns(JdbcClient jdbc) {
        return new EntityDef("campaigns", "marketing.campaigns", "campaign").events("campaign").sort("created_at DESC").hook(new CampaignHook(jdbc))
            .fields(text("name").req().max(200).search().sort(), text("channel").in("EMAIL", "SOCIAL", "EVENT", "WEBINAR", "ADS", "OTHER").filter(),
                text("status").in("DRAFT", "ACTIVE", "COMPLETED", "CANCELLED").filter().sort(), date("start_date").sort().filter(), date("end_date"),
                decimal("budget"), text("currency").max(3), uuid("owner_id").filter(), uuid("source_id"), uuid("segment_id"), uuid("template_id"),
                text("description").max(4000))
            .extra("(SELECT u.full_name FROM identity.users u WHERE u.id = t.owner_id) AS owner_name")
            .extra("(SELECT s.name FROM marketing.segments s WHERE s.id = t.segment_id) AS segment_name")
            .extra("(SELECT e.name FROM marketing.email_templates e WHERE e.id = t.template_id) AS template_name")
            .extra("(SELECT count(*) FROM marketing.campaign_members m WHERE m.campaign_id = t.id) AS member_count")
            .extra("(SELECT count(*) FROM sales.leads l WHERE l.campaign_id = t.id) AS lead_count")
            .extra("(SELECT coalesce(sum(c.amount), 0) FROM marketing.campaign_costs c WHERE c.campaign_id = t.id) AS spent");
    }
    @Bean EntityDef campaignCosts() {
        return new EntityDef("campaign-costs", "marketing.campaign_costs", "campaign").events("campaign_cost").sort("incurred_on DESC, created_at DESC")
            .fields(uuid("campaign_id").req().imm().filter(), decimal("amount").req().sort(), date("incurred_on").sort(), text("description").max(500));
    }
    @Bean EntityDef emailTemplates() {
        return new EntityDef("email-templates", "marketing.email_templates", "campaign").events("email_template").sort("name ASC")
            .fields(text("name").req().max(150).search().sort(), text("subject").req().max(300), text("body").req().max(20000), bool("active").filter());
    }
    @Bean EntityDef segments() {
        return new EntityDef("segments", "marketing.segments", "campaign").events("segment").sort("name ASC").hook(new SegmentHook())
            .fields(text("name").req().max(150).search().sort(), text("entity").req().imm().in("LEAD", "CONTACT").filter(), json("criteria"), text("description").max(1000));
    }
    @Bean EntityDef webForms() {
        return new EntityDef("web-forms", "marketing.web_forms", "campaign").events("web_form").sort("name ASC")
            .fields(text("name").req().max(150).search().sort(), uuid("campaign_id"), uuid("source_id"), bool("active").filter(),
                text("consent_text").max(1000), text("success_message").max(500), bool("require_phone"), text("public_key").sys())
            .extra("(SELECT c.name FROM marketing.campaigns c WHERE c.id = t.campaign_id) AS campaign_name");
    }
}
