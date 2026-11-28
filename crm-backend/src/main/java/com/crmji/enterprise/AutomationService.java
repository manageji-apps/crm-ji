package com.crmji.enterprise;

import com.crmji.integration.Event;
import com.crmji.integration.EventConsumer;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.postgresql.util.PGobject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Business rules and workflow actions (SRS 12.3, 12.4). A rule is data: a trigger event, a few conditions evaluated against the record the event is about,
 * and exactly one action from a closed list. There is no scripting and no arbitrary SQL: tables and columns come from allow-lists in this class.
 * Rules run as an event consumer behind the idempotency guard, and (rule, event) is unique in rule_runs, so redelivery never acts twice. Actions write
 * directly to the database without publishing events, so a rule cannot trigger itself or another rule in a loop.
 */
@Component
public class AutomationService implements EventConsumer {
    private static final Logger log = LoggerFactory.getLogger(AutomationService.class);

    /** aggregate type -> table and the column holding the responsible user */
    record Target(String table, String ownerCol, String taskLink, boolean tags) {}
    static final Map<String, Target> TARGETS = Map.ofEntries(
        Map.entry("lead", new Target("sales.leads", "owner_id", "lead_id", true)), Map.entry("account", new Target("sales.accounts", "owner_id", "account_id", true)),
        Map.entry("contact", new Target("sales.contacts", "owner_id", "contact_id", true)), Map.entry("opportunity", new Target("sales.opportunities", "owner_id", "opportunity_id", false)),
        Map.entry("ticket", new Target("support.tickets", "assignee_id", "ticket_id", false)), Map.entry("quotation", new Target("quotes.quotations", "owner_id", null, false)),
        Map.entry("contract", new Target("sales.contracts", "owner_id", null, false)), Map.entry("sales_order", new Target("sales.sales_orders", "owner_id", null, false)),
        Map.entry("subscription", new Target("sales.subscriptions", "owner_id", null, false)), Map.entry("task", new Target("sales.activities", "owner_id", null, false)),
        Map.entry("visit", new Target("sales.visits", "owner_id", null, false)));
    static final Set<String> OPS = Set.of("EQ", "NE", "GT", "GTE", "LT", "LTE", "CONTAINS", "IN", "EMPTY", "NOT_EMPTY");
    private static final Set<String> CONFIG_KEYS = Set.of("subject", "description", "priority", "dueInHours", "assignTo", "title", "body", "to", "tag", "userId");

    private final JdbcClient jdbc;
    private final ChatService chat;
    public AutomationService(JdbcClient jdbc, ChatService chat) { this.jdbc = jdbc; this.chat = chat; }

    @Override public String name() { return "automation-rules"; }
    @Override public boolean handles(String type) { return !type.startsWith("automation_rule.") && !type.startsWith("notification."); }

    @Override public void handle(Event e) {
        List<Map<String, Object>> rules = jdbc.sql("SELECT * FROM automation.rules WHERE active AND trigger_event = :t ORDER BY name").param("t", e.eventType()).query().listOfRows();
        if (rules.isEmpty()) return;
        Map<String, Object> record = loadRecord(e.aggregateType(), e.aggregateId());
        for (Map<String, Object> rule : rules) {
            long t0 = System.nanoTime();
            UUID ruleId = (UUID) rule.get("id");
            String status, detail = null;
            try {
                if (record == null) { status = "SKIPPED"; detail = "record no longer exists"; }
                else if (!matches(tree(rule.get("conditions")), record)) { status = "SKIPPED"; detail = "conditions not met"; }
                else { detail = act((String) rule.get("action"), tree(rule.get("action_config")), e.aggregateType(), e.aggregateId(), record, (UUID) rule.get("created_by")); status = "DONE"; }
            } catch (RuntimeException ex) { status = "FAILED"; detail = ex.getMessage(); log.warn("rule {} failed for event {}", rule.get("name"), e.eventId(), ex); }
            int fresh = jdbc.sql("""
                INSERT INTO automation.rule_runs (tenant_id, rule_id, event_id, status, detail, duration_ms) VALUES (:t, :r, :e, :s, :d, :ms) ON CONFLICT DO NOTHING""")
                .param("t", e.tenantId()).param("r", ruleId).param("e", e.eventId()).param("s", status).param("d", detail).param("ms", (int) ((System.nanoTime() - t0) / 1_000_000)).update();
            if (fresh > 0 && status.equals("DONE")) jdbc.sql("UPDATE automation.rules SET runs = runs + 1 WHERE id = :id").param("id", ruleId).update();
        }
    }

    // ------------------------------------------------------------------ evaluation
    Map<String, Object> loadRecord(String aggregateType, UUID id) {
        Target t = TARGETS.get(aggregateType);
        if (t == null || id == null) return null;
        return jdbc.sql("SELECT * FROM " + t.table() + " WHERE id = :id").param("id", id).query().listOfRows().stream().findFirst().orElse(null);
    }

    static JsonNode tree(Object v) {
        if (v == null) return Rows.tree("null");
        if (v instanceof PGobject g) return Rows.tree(g.getValue());
        if (v instanceof JsonNode n) return n;
        return Rows.tree(Rows.json(v));
    }

    boolean matches(JsonNode conditions, Map<String, Object> record) {
        if (conditions == null || !conditions.isArray()) return true;
        for (JsonNode c : conditions) {
            Object actual = record.get(Rows.snake(c.path("field").asText()));
            JsonNode expected = c.path("value");
            String op = c.path("op").asText();
            String a = actual == null ? null : (actual instanceof java.sql.Array ? "" : actual.toString());
            boolean ok = switch (op) {
                case "EQ" -> a != null && a.equalsIgnoreCase(expected.asText());
                case "NE" -> a == null || !a.equalsIgnoreCase(expected.asText());
                case "GT", "GTE", "LT", "LTE" -> compare(a, expected.asText(), op);
                case "CONTAINS" -> a != null && a.toLowerCase().contains(expected.asText().toLowerCase());
                case "IN" -> { boolean in = false; if (a != null && expected.isArray()) for (JsonNode x : expected) in |= a.equalsIgnoreCase(x.asText()); yield in; }
                case "EMPTY" -> a == null || a.isBlank();
                case "NOT_EMPTY" -> a != null && !a.isBlank();
                default -> false;
            };
            if (!ok) return false;
        }
        return true;
    }
    private static boolean compare(String a, String b, String op) {
        if (a == null) return false;
        try {
            int cmp = new java.math.BigDecimal(a).compareTo(new java.math.BigDecimal(b));
            return switch (op) { case "GT" -> cmp > 0; case "GTE" -> cmp >= 0; case "LT" -> cmp < 0; default -> cmp <= 0; };
        } catch (NumberFormatException ex) {
            int cmp = a.compareTo(b);                                             // ISO dates and timestamps order correctly as text
            return switch (op) { case "GT" -> cmp > 0; case "GTE" -> cmp >= 0; case "LT" -> cmp < 0; default -> cmp <= 0; };
        }
    }

    // ------------------------------------------------------------------ actions
    private String act(String action, JsonNode cfg, String type, UUID id, Map<String, Object> record, UUID ruleAuthor) {
        Target t = TARGETS.get(type);
        UUID owner = t.ownerCol() == null ? null : (UUID) record.get(t.ownerCol());
        switch (action) {
            case "CREATE_TASK" -> {
                UUID assignee = resolveUser(cfg.path("assignTo").asText("OWNER"), owner, ruleAuthor);
                if (assignee == null) throw new IllegalStateException("no user to assign the task to");
                String subject = fill(cfg.path("subject").asText("Follow up"), record);
                int hours = Math.max(0, Math.min(24 * 365, cfg.path("dueInHours").asInt(24)));
                String link = t.taskLink();
                jdbc.sql("INSERT INTO sales.activities (tenant_id, type, subject, description, priority, due_at, owner_id" + (link == null ? "" : ", " + link) + ") VALUES (:t, 'TASK', :s, :d, :p, now() + make_interval(hours => :h), :o"
                    + (link == null ? "" : ", :link") + ")")
                    .param("t", com.crmji.shared.TenantContext.require()).param("s", subject).param("d", fill(cfg.path("description").asText(null), record))
                    .param("p", cfg.path("priority").asText("NORMAL")).param("h", hours).param("o", assignee).param("link", id).update();
                return "task created for " + assignee;
            }
            case "NOTIFY" -> {
                String to = cfg.path("to").asText("OWNER");
                List<UUID> users = new ArrayList<>();
                if (to.startsWith("ROLE:")) users.addAll(jdbc.sql("SELECT DISTINCT ur.user_id FROM identity.user_roles ur JOIN identity.roles r ON r.id = ur.role_id JOIN identity.users u ON u.id = ur.user_id WHERE r.code = :c AND u.status <> 'DEACTIVATED'")
                    .param("c", to.substring(5)).query(UUID.class).list());
                else { UUID u = resolveUser(to, owner, ruleAuthor); if (u != null) users.add(u); }
                if (users.isEmpty()) throw new IllegalStateException("nobody to notify");
                for (UUID u : users) chat.notify(u, "AUTOMATION", fill(cfg.path("title").asText("Automation"), record), fill(cfg.path("body").asText(null), record), type, id);
                return "notified " + users.size();
            }
            case "ADD_TAG" -> {
                if (!t.tags()) throw new IllegalStateException(type + " records have no tags");
                String tag = cfg.path("tag").asText();
                jdbc.sql("UPDATE " + t.table() + " SET tags = array_append(tags, :tag) WHERE id = :id AND NOT (:tag = ANY (tags))").param("tag", tag).param("id", id).update();
                return "tag " + tag;
            }
            case "ASSIGN_OWNER" -> {
                if (t.ownerCol() == null || !t.ownerCol().equals("owner_id")) throw new IllegalStateException(type + " records cannot be assigned by a rule");
                UUID u = UUID.fromString(cfg.path("userId").asText());
                jdbc.sql("UPDATE " + t.table() + " SET owner_id = :u, updated_at = now(), version = version + 1 WHERE id = :id AND EXISTS (SELECT 1 FROM identity.users WHERE id = :u AND status <> 'DEACTIVATED')").param("u", u).param("id", id).update();
                return "assigned to " + u;
            }
            default -> throw new IllegalStateException("unknown action " + action);
        }
    }
    private UUID resolveUser(String who, UUID owner, UUID author) {
        if (who.equals("OWNER")) return owner != null ? owner : author;
        try { return UUID.fromString(who); } catch (IllegalArgumentException e) { return author; }
    }
    /** {{field}} placeholders in rule text are replaced from the record (plain values only, never evaluated). */
    static String fill(String text, Map<String, Object> record) {
        if (text == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{\\{\\s*([a-zA-Z_]+)\\s*}}").matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) { Object v = record.get(Rows.snake(m.group(1))); m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(v == null || v instanceof java.sql.Array ? "" : v.toString())); }
        return m.appendTail(sb).toString();
    }

    // ------------------------------------------------------------------ validation (used when a rule is saved) and dry run
    static void validate(String triggerEvent, String action, JsonNode conditions, JsonNode cfg) {
        if (triggerEvent == null || !triggerEvent.matches("^[a-z_]+\\.[a-z_.]+$")) throw ApiException.invalid("triggerEvent", "must look like lead.created or opportunity.won");
        String agg = triggerEvent.substring(0, triggerEvent.indexOf('.'));
        if (!TARGETS.containsKey(agg)) throw ApiException.invalid("triggerEvent", "rules cannot be triggered by " + agg + " events");
        if (conditions != null && !conditions.isNull()) {
            if (!conditions.isArray() || conditions.size() > 10) throw ApiException.invalid("conditions", "must be a list of at most 10 conditions");
            for (JsonNode c : conditions) {
                if (!c.path("field").asText().matches("^[a-zA-Z_]{1,60}$")) throw ApiException.invalid("conditions", "has an invalid field name");
                if (!OPS.contains(c.path("op").asText())) throw ApiException.invalid("conditions", "operator must be one of " + OPS);
            }
        }
        JsonNode c = cfg == null || cfg.isNull() ? Rows.tree("{}") : cfg;
        if (!c.isObject()) throw ApiException.invalid("actionConfig", "must be an object");
        c.fieldNames().forEachRemaining(k -> { if (!CONFIG_KEYS.contains(k)) throw ApiException.invalid("actionConfig", "unknown setting " + k); });
        switch (action == null ? "" : action) {
            case "CREATE_TASK" -> { if (c.path("subject").asText("").isBlank()) throw ApiException.invalid("actionConfig", "needs a subject"); }
            case "NOTIFY" -> { if (c.path("title").asText("").isBlank()) throw ApiException.invalid("actionConfig", "needs a title"); }
            case "ADD_TAG" -> { if (!c.path("tag").asText("").matches("^[\\w .-]{1,40}$")) throw ApiException.invalid("actionConfig", "needs a tag of up to 40 plain characters"); }
            case "ASSIGN_OWNER" -> { try { UUID.fromString(c.path("userId").asText()); } catch (IllegalArgumentException ex) { throw ApiException.invalid("actionConfig", "needs the id of the user to assign to"); } }
            default -> throw ApiException.invalid("action", "must be CREATE_TASK, NOTIFY, ADD_TAG or ASSIGN_OWNER");
        }
    }

    /** Workflow testing: would this rule fire for this record? Nothing is changed. */
    public Map<String, Object> dryRun(UUID ruleId, UUID recordId) {
        Map<String, Object> rule = jdbc.sql("SELECT * FROM automation.rules WHERE id = :id").param("id", ruleId).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Rule"));
        String trigger = (String) rule.get("trigger_event");
        Map<String, Object> rec = loadRecord(trigger.substring(0, trigger.indexOf('.')), recordId);
        if (rec == null) throw ApiException.notFound("Record");
        return Map.of("wouldFire", matches(tree(rule.get("conditions")), rec), "action", rule.get("action"), "active", rule.get("active"));
    }
}
