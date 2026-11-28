package com.crmji.ai;

import com.crmji.audit.AuditService;
import com.crmji.organization.SettingsService;
import com.crmji.sales.LeadHook;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.CrudService;
import com.crmji.shared.EntityRegistry;
import com.crmji.shared.Rows;
import com.crmji.support.TicketService;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * AI assistance (SRS 5.16, 9.2). Principles, each covered by a test:
 * the caller's own permissions decide what the assistant may read (an invisible record is a 404, never an answer);
 * output is advice only (nothing here writes to a CRM record or sends anything); a model is optional and any failure falls back to rules;
 * answers from the knowledge base cite approved articles only; every call is logged without its content.
 */
@Service
public class AiService {
    public record RecordIn(String entity, UUID id) {}
    public record AskIn(String question) {}
    public record DraftIn(String entity, UUID id, String instruction) {}
    public record SettingsIn(Boolean enabled) {}

    private static final Set<String> PRIORITIES = Set.of("LOW", "NORMAL", "HIGH");
    private static final Set<String> STOP = Set.of("the", "and", "for", "with", "what", "how", "does", "can", "our", "are", "you", "your", "about", "from", "that", "this", "have", "who", "when", "where", "which", "should", "would", "could", "is", "do", "to", "of", "in", "on", "it", "a", "an", "we", "i");

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AiGateway gateway;
    private final SettingsService settings;
    private final AuditService audit;
    private final CrudService crud;
    private final EntityRegistry registry;
    private final TicketService tickets;

    public AiService(JdbcClient jdbc, PlatformTransactionManager tm, AiGateway gateway, SettingsService settings, AuditService audit,
                     CrudService crud, EntityRegistry registry, TicketService tickets) {
        this.jdbc = jdbc; this.tx = new TransactionTemplate(tm); this.gateway = gateway; this.settings = settings; this.audit = audit;
        this.crud = crud; this.registry = registry; this.tickets = tickets;
    }

    /** What the gathered record looks like to the assistant: a headline, plain fact lines (no e-mail or phone), and the raw row for the rules. */
    record Facts(String entity, String title, List<String> lines, Map<String, Object> raw) {}

    // ------------------------------------------------------------------ settings and status

    public Map<String, Object> status() {
        CrmPrincipal.require().need("ai.use");
        AiProvider p = gateway.provider();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", tx.execute(s -> settings.getBool("ai.enabled", false)));
        m.put("provider", p.name());
        m.put("model", p.model());
        m.put("languageModel", p.languageModel());
        m.put("promptsLeaveYourServers", p.languageModel() && !p.local());
        m.put("note", p.languageModel() ? "Answers are written by a language model and checked by the server; they are suggestions, never actions."
            : "No language model is connected. Summaries and suggestions come from transparent rules, and knowledge answers quote your approved articles.");
        return m;
    }

    public Map<String, Object> setEnabled(SettingsIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ai.admin");
        if (in == null || in.enabled() == null) throw ApiException.invalid("enabled", "is required");
        tx.executeWithoutResult(s -> {
            settings.put("ai.enabled", in.enabled(), p.userId());
            audit.record(in.enabled() ? "AI_ENABLED" : "AI_DISABLED", "ai", p.tenantId(), Map.of("provider", gateway.provider().name()));
        });
        return status();
    }

    private void requireEnabled() {
        if (!Boolean.TRUE.equals(tx.execute(s -> settings.getBool("ai.enabled", false))))
            throw ApiException.conflict("AI_DISABLED", "AI assistance is turned off for this organisation. An administrator can turn it on in the AI settings.");
    }

    // ------------------------------------------------------------------ record assistance

    public Map<String, Object> summarize(RecordIn in) {
        CrmPrincipal p = gate("ai.use");
        Facts f = facts(in, false);
        String fallback = f.title() + "\n" + String.join("\n", f.lines().stream().map(l -> "- " + l).toList());
        AiGateway.Result r = gateway.generate("Write a short summary (at most 120 words) of this " + f.entity().toLowerCase() + " for a colleague who has not seen it. Plain text, no markdown.", f.title() + "\n" + String.join("\n", f.lines()));
        String text = r.fromModel() ? r.text() : fallback;
        Map<String, Object> out = envelope(r, "SUMMARIZE", in, p, f.title() + String.join("", f.lines()), text);
        out.put("summary", text);
        return out;
    }

    public Map<String, Object> nextActions(RecordIn in) {
        CrmPrincipal p = gate("ai.use");
        Facts f = facts(in, false);
        List<Map<String, Object>> rules = ruleActions(f);
        AiGateway.Result r = gateway.generate("Suggest at most 4 next actions for the owner of this " + f.entity().toLowerCase()
            + ". Answer ONLY with a JSON array of objects with keys title (max 100 chars), reason (max 200 chars) and priority (LOW, NORMAL or HIGH).",
            f.title() + "\n" + String.join("\n", f.lines()));
        List<Map<String, Object>> actions = rules;
        String note = null;
        boolean modelUsed = false;
        if (r.fromModel()) {
            List<Map<String, Object>> parsed = parseActions(r.text());
            if (parsed != null) { actions = parsed; modelUsed = true; } else note = "The model's answer was not in the expected form, so rule-based suggestions are shown.";
        }
        AiGateway.Result shown = modelUsed ? r : new AiGateway.Result(null, "RULES", r.provider(), r.model(), r.redactions(), r.latencyMs(), r.error());
        Map<String, Object> out = envelope(shown, "NEXT_ACTIONS", in, p, f.title() + String.join("", f.lines()), actions.toString());
        out.put("actions", actions);
        out.put("requiresConfirmation", true);       // suggestions only; the user decides and creates any task themselves
        if (note != null) out.put("note", note);
        return out;
    }

    public Map<String, Object> draftEmail(DraftIn in) {
        CrmPrincipal p = gate("ai.use");
        String entity = in.entity() == null ? "" : in.entity().toUpperCase();
        if (!entity.equals("LEAD") && !entity.equals("TICKET")) throw ApiException.invalid("entity", "E-mail drafts are available for LEAD and TICKET");
        Facts f = facts(new RecordIn(entity, in.id()), true);     // true: leave internal notes out of anything that may reach a customer
        String name = String.valueOf(f.raw().getOrDefault("name", f.raw().getOrDefault("requester_name", "there")));
        String first = name.isBlank() || "null".equals(name) ? "there" : name.split("\\s+")[0];
        String subject = entity.equals("TICKET") ? "Re: " + f.raw().get("subject") : "Following up";
        String body = entity.equals("TICKET")
            ? "Hello " + first + ",\n\nThank you for contacting us about \"" + f.raw().get("subject") + "\". [Write the update for the customer here.]\n\nKind regards"
            : "Hello " + first + ",\n\nThank you for your interest" + (f.raw().get("company") != null ? " on behalf of " + f.raw().get("company") : "") + ". [Add the points you want to cover.]\n\nKind regards";
        String extra = in.instruction() == null || in.instruction().isBlank() ? "" : "\nThe sender asks: " + in.instruction().substring(0, Math.min(300, in.instruction().length()));
        AiGateway.Result r = gateway.generate("Draft a polite, short e-mail from the sender to the person described. First line must be 'Subject: ...'. Do not promise discounts, dates or anything not in the facts."
            + extra, f.title() + "\n" + String.join("\n", f.lines()));
        if (r.fromModel()) {
            String t = r.text();
            if (t.regionMatches(true, 0, "subject:", 0, 8)) {
                int nl = t.indexOf('\n');
                subject = (nl < 0 ? t.substring(8) : t.substring(8, nl)).strip();
                body = nl < 0 ? "" : t.substring(nl + 1).strip();
            } else body = t;
        }
        Map<String, Object> out = envelope(r, "DRAFT_EMAIL", new RecordIn(entity, in.id()), p, f.title() + String.join("", f.lines()), body);
        out.put("subject", subject);
        out.put("body", body);
        out.put("requiresConfirmation", true);        // a draft is shown to the user; nothing is sent from here
        out.put("sent", false);
        if (entity.equals("LEAD") && !Boolean.TRUE.equals(f.raw().get("consent_marketing")))
            out.put("note", "This lead has not given marketing consent. Use the draft only for a direct reply, not for a campaign.");
        return out;
    }

    private CrmPrincipal gate(String perm) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need(perm);
        requireEnabled();
        return p;
    }

    private Map<String, Object> envelope(AiGateway.Result r, String task, RecordIn in, CrmPrincipal p, String prompt, String output) {
        String status = r.fromModel() ? "OK" : (r.error() != null ? "DEGRADED" : "OK");
        UUID id = log(p, task, in == null ? null : in.entity(), in == null ? null : in.id(), r, status, prompt.length(), output.length());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", id);
        m.put("generatedBy", r.generatedBy());
        m.put("provider", r.provider());
        m.put("model", r.model());
        if (r.error() != null) m.put("degraded", "The model could not be used, so rule-based output is shown.");
        return m;
    }

    private UUID log(CrmPrincipal p, String task, String entity, UUID entityId, AiGateway.Result r, String status, int promptChars, int outChars) {
        return tx.execute(s -> jdbc.sql("""
            INSERT INTO ai.requests (tenant_id, user_id, task, entity, entity_id, provider, model, generated_by, status, redactions, prompt_chars, output_chars, latency_ms, error)
            VALUES (platform.current_tenant(), :u, :task, :e, :eid, :prov, :model, :gb, :st, :red, :pc, :oc, :ms, :err) RETURNING id""")
            .param("u", p.userId()).param("task", task).param("e", entity == null ? null : entity.toUpperCase()).param("eid", entityId)
            .param("prov", r.provider()).param("model", r.model()).param("gb", r.generatedBy()).param("st", status).param("red", r.redactions())
            .param("pc", promptChars).param("oc", outChars).param("ms", (int) Math.min(Integer.MAX_VALUE, r.latencyMs()))
            .param("err", r.error() == null ? null : r.error().substring(0, Math.min(300, r.error().length()))).query(UUID.class).single());
    }

    // ------------------------------------------------------------------ gathering facts under the caller's own permissions

    Facts facts(RecordIn in, boolean forCustomer) {
        if (in == null || in.entity() == null || in.id() == null) throw ApiException.invalid("entity", "entity and id are required");
        CrmPrincipal p = CrmPrincipal.require();
        String e = in.entity().toUpperCase();
        return tx.execute(s -> switch (e) {
            case "LEAD" -> leadFacts(p, in.id());
            case "OPPORTUNITY" -> opportunityFacts(p, in.id());
            case "ACCOUNT" -> accountFacts(p, in.id());
            case "TICKET" -> ticketFacts(p, in.id(), forCustomer);
            default -> throw ApiException.invalid("entity", "must be LEAD, OPPORTUNITY, ACCOUNT or TICKET");
        });
    }

    private Map<String, Object> visible(CrmPrincipal p, String resource, String perm, UUID id) {
        p.need(perm);
        return crud.load(registry.require(resource), id, false);     // 404 when the row is missing or outside the caller's scope
    }

    private List<String> recentActivities(CrmPrincipal p, String col, UUID id) {
        boolean all = p.has("activity.all");
        List<String> out = new ArrayList<>();
        if (!p.has("activity.read")) return out;
        for (Map<String, Object> a : jdbc.sql("SELECT type, subject, status, due_at, completed_at FROM sales.activities WHERE " + col + " = :id AND (CAST(:all AS boolean) OR owner_id = :me) ORDER BY coalesce(completed_at, due_at, created_at) DESC LIMIT 5")
            .param("id", id).param("all", all).param("me", p.userId()).query().listOfRows())
            out.add("Activity: " + a.get("type") + " \"" + a.get("subject") + "\" (" + a.get("status").toString().toLowerCase() + (a.get("due_at") != null ? ", due " + a.get("due_at").toString().substring(0, 10) : "") + ")");
        return out;
    }

    private Facts leadFacts(CrmPrincipal p, UUID id) {
        Map<String, Object> r = visible(p, "leads", "lead.read", id);
        List<String> l = new ArrayList<>();
        l.add("Status " + r.get("status") + (r.get("rating") != null ? ", rated " + r.get("rating") : "") + ", score " + r.get("score") + " of 100.");
        if (r.get("company") != null) l.add("Company: " + r.get("company") + (r.get("job_title") != null ? ", contact is " + r.get("job_title") : "") + ".");
        if (r.get("estimated_value") != null) l.add("Estimated value: " + r.get("estimated_value") + " " + (r.get("currency") == null ? "" : r.get("currency")) + ".");
        if (r.get("requirements") != null) l.add("Requirements: " + r.get("requirements"));
        if (r.get("disqualify_reason") != null) l.add("Disqualified because: " + r.get("disqualify_reason"));
        l.add("Marketing consent: " + (Boolean.TRUE.equals(r.get("consent_marketing")) ? "given" : "not given") + ".");
        if (r.get("duplicate_of") != null) l.add("Possible duplicate of another lead.");
        l.addAll(recentActivities(p, "lead_id", id));
        return new Facts("LEAD", "Lead " + r.get("name"), l, r);
    }

    private Facts opportunityFacts(CrmPrincipal p, UUID id) {
        Map<String, Object> r = visible(p, "opportunities", "opportunity.read", id);
        List<String> l = new ArrayList<>();
        String stage = jdbc.sql("SELECT name FROM sales.pipeline_stages WHERE id = :s").param("s", r.get("stage_id")).query(String.class).optional().orElse("unknown");
        String acct = jdbc.sql("SELECT name FROM sales.accounts WHERE id = :a").param("a", r.get("account_id")).query(String.class).optional().orElse(null);
        l.add("Status " + r.get("status") + ", stage " + stage + ", probability " + r.get("probability") + "%.");
        l.add("Amount " + r.get("amount") + " " + r.get("currency") + (acct != null ? " with " + acct : "") + ".");
        if (r.get("expected_close_date") != null) l.add("Expected close date " + r.get("expected_close_date") + ".");
        if (r.get("next_action") != null) l.add("Planned next action: " + r.get("next_action") + (r.get("next_action_date") != null ? " on " + r.get("next_action_date") : "") + ".");
        if (r.get("competitor") != null) l.add("Competitor: " + r.get("competitor") + ".");
        if (r.get("lost_reason") != null) l.add("Lost because: " + r.get("lost_reason"));
        l.addAll(recentActivities(p, "opportunity_id", id));
        return new Facts("OPPORTUNITY", "Opportunity " + r.get("name"), l, r);
    }

    private Facts accountFacts(CrmPrincipal p, UUID id) {
        Map<String, Object> r = visible(p, "accounts", "account.read", id);
        List<String> l = new ArrayList<>();
        if (r.get("industry") != null) l.add("Industry: " + r.get("industry") + ".");
        if (r.get("city") != null) l.add("City: " + r.get("city") + ".");
        long contacts = jdbc.sql("SELECT count(*) FROM sales.contacts WHERE account_id = :a").param("a", id).query(Long.class).single();
        l.add(contacts + " contact(s) on file.");
        if (p.has("opportunity.read")) {
            Map<String, Object> o = jdbc.sql("SELECT count(*) FILTER (WHERE status = 'OPEN') AS open_deals, coalesce(sum(amount) FILTER (WHERE status = 'OPEN'), 0) AS open_value, count(*) FILTER (WHERE status = 'WON') AS won FROM sales.opportunities WHERE account_id = :a AND (CAST(:all AS boolean) OR owner_id = :me)")
                .param("a", id).param("all", p.has("opportunity.all")).param("me", p.userId()).query().singleRow();
            l.add(o.get("open_deals") + " open deal(s) worth " + o.get("open_value") + ", " + o.get("won") + " won so far.");
        }
        l.addAll(recentActivities(p, "account_id", id));
        return new Facts("ACCOUNT", "Account " + r.get("name"), l, r);
    }

    @SuppressWarnings("unchecked")
    private Facts ticketFacts(CrmPrincipal p, UUID id, boolean forCustomer) {
        p.need("ticket.read");
        Map<String, Object> t = tickets.get(id);            // the ticket service applies its own visibility rules (404 when not allowed)
        Map<String, Object> raw = new LinkedHashMap<>();
        t.forEach((k, v) -> raw.put(Rows.snake(k), v));
        List<String> l = new ArrayList<>();
        l.add("Ticket " + t.get("number") + ", status " + t.get("status") + ", priority " + t.get("priority") + ".");
        if (t.get("description") != null) l.add("Problem: " + t.get("description"));
        if (Boolean.TRUE.equals(t.get("responseBreached"))) l.add("The response time target has been missed.");
        if (Boolean.TRUE.equals(t.get("resolutionBreached"))) l.add("The resolution time target has been missed.");
        if (t.get("resolution") != null) l.add("Resolution: " + t.get("resolution"));
        List<Map<String, Object>> comments = (List<Map<String, Object>>) t.get("comments");
        int from = Math.max(0, comments.size() - 5);
        for (Map<String, Object> c : comments.subList(from, comments.size())) {
            if (forCustomer && Boolean.TRUE.equals(c.get("internal"))) continue;
            String body = String.valueOf(c.get("body"));
            l.add((Boolean.TRUE.equals(c.get("internal")) ? "Internal note: " : Boolean.TRUE.equals(c.get("fromCustomer")) ? "Customer wrote: " : "Agent replied: ") + body.substring(0, Math.min(400, body.length())));
        }
        return new Facts("TICKET", "Ticket " + t.get("number") + ": " + t.get("subject"), l, raw);
    }

    // ------------------------------------------------------------------ rule-based suggestions (always available, always explainable)

    private List<Map<String, Object>> ruleActions(Facts f) {
        List<Map<String, Object>> a = new ArrayList<>();
        Map<String, Object> r = f.raw();
        switch (f.entity()) {
            case "LEAD" -> {
                String st = String.valueOf(r.get("status"));
                int score = ((Number) r.get("score")).intValue();
                if (st.equals("CONVERTED") || st.equals("DISQUALIFIED")) { a.add(act("No action needed", "The lead is " + st.toLowerCase() + ".", "LOW")); break; }
                if (r.get("first_contact_at") == null && st.equals("NEW")) a.add(act("Make first contact", "The lead is new and has not been contacted" + (score >= 60 ? "; its score of " + score + " makes it a priority." : "."), score >= 60 ? "HIGH" : "NORMAL"));
                if (r.get("phone") == null) a.add(act("Find a phone number", "No phone number is on file, which limits how the lead can be reached.", "NORMAL"));
                if (r.get("duplicate_of") != null) a.add(act("Review the possible duplicate", "Another lead shares this e-mail address or phone number.", "NORMAL"));
                if (st.equals("CONTACTED") && score >= 60) a.add(act("Qualify the lead", "Already contacted and scoring " + score + ": decide whether it is qualified.", "HIGH"));
                if (f.lines().stream().noneMatch(x -> x.startsWith("Activity:"))) a.add(act("Schedule a follow-up task", "There is no recorded activity for this lead.", "NORMAL"));
            }
            case "OPPORTUNITY" -> {
                if (!"OPEN".equals(r.get("status"))) { a.add(act("No action needed", "The opportunity is " + String.valueOf(r.get("status")).toLowerCase() + ".", "LOW")); break; }
                if (r.get("next_action_date") == null) a.add(act("Set a next action", "No next step is planned.", "HIGH"));
                else if (LocalDate.parse(r.get("next_action_date").toString()).isBefore(LocalDate.now())) a.add(act("Do or reschedule the overdue next action", "The planned next action date has passed.", "HIGH"));
                if (r.get("expected_close_date") != null && LocalDate.parse(r.get("expected_close_date").toString()).isBefore(LocalDate.now())) a.add(act("Update the expected close date", "It is in the past while the deal is still open.", "HIGH"));
                if (r.get("primary_contact_id") == null) a.add(act("Add a primary contact", "Nobody is named as the contact for this deal.", "NORMAL"));
                if (f.lines().stream().noneMatch(x -> x.startsWith("Activity:"))) a.add(act("Log a conversation", "No activity is recorded against this deal.", "NORMAL"));
            }
            case "TICKET" -> {
                String st = String.valueOf(r.get("status"));
                if (st.equals("CLOSED") || st.equals("RESOLVED")) { a.add(act("No action needed", "The ticket is " + st.toLowerCase() + ".", "LOW")); break; }
                if (Boolean.TRUE.equals(r.get("response_breached")) || Boolean.TRUE.equals(r.get("resolution_breached"))) a.add(act("Escalate: a time target is missed", "The service level has been breached.", "HIGH"));
                if (r.get("assignee_id") == null) a.add(act("Assign the ticket", "Nobody owns this ticket.", "HIGH"));
                if (r.get("first_response_at") == null) a.add(act("Send the first response", "The customer has not had a reply yet.", "HIGH"));
                if (st.equals("PENDING_CUSTOMER")) a.add(act("Follow up with the customer", "The ticket is waiting for the customer's answer.", "NORMAL"));
            }
            default -> {
                if (f.lines().stream().anyMatch(x -> x.startsWith("0 open deal"))) a.add(act("Look for a new opportunity", "The account has no open deals.", "NORMAL"));
                if (f.lines().stream().anyMatch(x -> x.startsWith("0 contact"))) a.add(act("Add a contact", "There is nobody to talk to on file.", "NORMAL"));
            }
        }
        if (a.isEmpty()) a.add(act("No urgent action found", "The record looks up to date.", "LOW"));
        return a.size() > 5 ? a.subList(0, 5) : a;
    }
    private static Map<String, Object> act(String title, String reason, String priority) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title); m.put("reason", reason); m.put("priority", priority);
        return m;
    }

    /** Model output is only used when it is a short JSON array of well-formed suggestions; anything else is rejected (SRS 9.2). */
    static List<Map<String, Object>> parseActions(String text) {
        try {
            String t = text.strip();
            int s = t.indexOf('['), e = t.lastIndexOf(']');
            if (s < 0 || e < s) return null;
            JsonNode n = Rows.tree(t.substring(s, e + 1));
            if (n == null || !n.isArray() || n.isEmpty() || n.size() > 5) return null;
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode x : n) {
                if (!x.path("title").isTextual() || x.path("title").asText().isBlank() || x.path("title").asText().length() > 120) return null;
                String reason = x.path("reason").isTextual() ? x.path("reason").asText() : "";
                String prio = x.path("priority").asText("NORMAL").toUpperCase();
                if (reason.length() > 300 || !PRIORITIES.contains(prio)) return null;
                out.add(act(x.path("title").asText().strip(), reason.strip(), prio));
            }
            return out;
        } catch (Exception ex) { return null; }
    }

    // ------------------------------------------------------------------ knowledge questions (retrieval over approved articles)

    public Map<String, Object> ask(AskIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ai.use");
        p.need("knowledge.read");
        requireEnabled();
        String q = in == null || in.question() == null ? "" : in.question().strip();
        if (q.length() < 3) throw ApiException.invalid("question", "Please ask a question");
        if (q.length() > 500) throw ApiException.invalid("question", "Please keep the question under 500 characters");
        List<String> terms = terms(q);
        List<Map<String, Object>> passages = terms.isEmpty() ? List.of() : retrieve(terms);
        Map<String, Object> out = new LinkedHashMap<>();
        AiGateway.Result none = new AiGateway.Result(null, "RULES", gateway.provider().name(), gateway.provider().model(), 0, 0, null);
        if (passages.isEmpty()) {
            UUID id = log(p, "ASK", null, null, none, "NO_ANSWER", q.length(), 0);
            out.put("requestId", id); out.put("answered", false); out.put("generatedBy", "RULES");
            out.put("answer", "I could not find this in the approved knowledge articles. Nothing was guessed.");
            out.put("citations", List.of());
            return out;
        }
        StringBuilder data = new StringBuilder();
        for (Map<String, Object> ps : passages) data.append("[").append(ps.get("title")).append("]\n").append(ps.get("excerpt")).append("\n\n");
        AiGateway.Result r = gateway.generate("Answer the question using only the articles. Be brief. If the articles do not answer it, say that you do not know. Question: " + q, data.toString());
        String answer = r.fromModel() ? r.text() : "From \"" + passages.get(0).get("title") + "\": " + passages.get(0).get("excerpt");
        UUID id = log(p, "ASK", null, null, r, r.fromModel() || r.error() == null ? "OK" : "DEGRADED", q.length() + data.length(), answer.length());
        out.put("requestId", id); out.put("answered", true); out.put("generatedBy", r.generatedBy()); out.put("provider", r.provider());
        out.put("answer", answer);
        List<Map<String, Object>> cites = new ArrayList<>();
        for (Map<String, Object> ps : passages) cites.add(Map.of("articleId", ps.get("articleId"), "title", ps.get("title"), "excerpt", ps.get("excerpt")));
        out.put("citations", cites);             // always the articles that were retrieved, never something the model claims
        if (r.error() != null) out.put("degraded", "The model could not be used, so the best matching article text is shown.");
        return out;
    }

    static List<String> terms(String q) {
        Set<String> t = new LinkedHashSet<>();
        for (String w : q.toLowerCase().split("[^a-z0-9]+")) if (w.length() >= 3 && !STOP.contains(w)) t.add(w);
        return new ArrayList<>(t);
    }

    private static String stem(String w) { return w.length() > 5 ? w.substring(0, 5) : w; }

    private List<Map<String, Object>> retrieve(List<String> terms) {
        String orQuery = String.join(" | ", terms);
        return tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.sql("""
                SELECT id, title, body, ts_rank_cd(tsv, to_tsquery('english', :q)) AS rank
                FROM ai.knowledge_articles WHERE status = 'APPROVED' AND tsv @@ to_tsquery('english', :q)
                ORDER BY rank DESC, title LIMIT 5""").param("q", orQuery).query().listOfRows();
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> a : rows) {
                String title = (String) a.get("title"), body = (String) a.get("body");
                String hay = (title + " " + body).toLowerCase();
                long hit = terms.stream().filter(w -> hay.contains(stem(w))).count();
                if (terms.size() >= 2 && hit * 2 < terms.size()) continue;        // matched too few of the words asked about
                String best = null; long bestHits = -1;
                for (String para : body.split("\\n\\s*\\n")) {
                    String pl = para.toLowerCase();
                    long h = terms.stream().filter(w -> pl.contains(stem(w))).count();
                    if (h > bestHits) { bestHits = h; best = para.strip(); }
                }
                if (best == null) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("articleId", a.get("id")); m.put("title", title);
                m.put("excerpt", best.length() > 900 ? best.substring(0, 900) + "..." : best);
                out.add(m);
                if (out.size() == 3) break;
            }
            return out;
        });
    }

    // ------------------------------------------------------------------ lead scoring: explanation and honest evaluation

    public Map<String, Object> explainScore(UUID leadId) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ai.use");
        Map<String, Object> lead = tx.execute(s -> visible(p, "leads", "lead.read", leadId));
        List<Map<String, Object>> factors = LeadHook.factors(lead);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("leadId", leadId);
        out.put("score", LeadHook.score(lead));
        out.put("factors", factors);
        out.put("method", "Transparent additive rules (maximum 100). It is not a trained model.");
        return out;
    }

    /** Compares scores of leads that already have an outcome. AUC: chance that a converted lead scored higher than a disqualified one (0.5 = no better than a coin toss). */
    public Map<String, Object> evaluateScoring() {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("report.read");
        if (!p.has("lead.all")) throw ApiException.forbidden("Evaluating lead scoring needs access to all leads");
        return tx.execute(s -> {
            List<Map<String, Object>> bands = new ArrayList<>();
            long decided = 0, conv = 0, dq = 0;
            for (int lo = 0; lo < 100; lo += 20) {
                int hi = lo + 19 + (lo == 80 ? 1 : 0);
                Map<String, Object> r = jdbc.sql("SELECT count(*) AS leads, count(*) FILTER (WHERE status = 'CONVERTED') AS converted, count(*) FILTER (WHERE status = 'DISQUALIFIED') AS disqualified FROM sales.leads WHERE score BETWEEN :lo AND :hi")
                    .param("lo", lo).param("hi", hi).query().singleRow();
                long c = ((Number) r.get("converted")).longValue(), d = ((Number) r.get("disqualified")).longValue();
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("band", lo + "-" + hi); b.put("leads", r.get("leads")); b.put("converted", c); b.put("disqualified", d);
                b.put("conversionRatePercent", c + d == 0 ? null : Math.round(c * 1000.0 / (c + d)) / 10.0);
                bands.add(b);
                conv += c; dq += d;
            }
            decided = conv + dq;
            List<Integer> won = jdbc.sql("SELECT score FROM sales.leads WHERE status = 'CONVERTED' LIMIT 20000").query(Integer.class).list();
            List<Integer> lost = jdbc.sql("SELECT score FROM sales.leads WHERE status = 'DISQUALIFIED' LIMIT 20000").query(Integer.class).list();
            Double auc = won.isEmpty() || lost.isEmpty() ? null : auc(won, lost);
            String verdict = decided < 30 || conv < 5 || dq < 5 ? "NOT_ENOUGH_DATA" : auc >= 0.65 ? "USEFUL" : "WEAK";
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("bands", bands); out.put("converted", conv); out.put("disqualified", dq);
            out.put("auc", auc == null ? null : Math.round(auc * 1000) / 1000.0);
            out.put("verdict", verdict);
            out.put("explanation", switch (verdict) {
                case "NOT_ENOUGH_DATA" -> "At least 30 leads with an outcome (5 converted and 5 disqualified) are needed before the score can be judged. Until then treat it as a guide, not a prediction.";
                case "USEFUL" -> "Converted leads usually scored higher than disqualified ones. Keep checking as data grows.";
                default -> "The score does not separate converted from disqualified leads well. Do not rely on it for prioritisation.";
            });
            out.put("method", "Transparent additive rules, not a trained model; evaluated on past outcomes in this tenant only.");
            return out;
        });
    }

    static double auc(List<Integer> pos, List<Integer> neg) {
        List<Integer> sorted = new ArrayList<>(neg);
        java.util.Collections.sort(sorted);
        double sum = 0;
        for (int x : pos) {
            int lo = lower(sorted, x), hi = lower(sorted, x + 1);      // negatives below x, and ties
            sum += lo + 0.5 * (hi - lo);
        }
        return sum / ((double) pos.size() * neg.size());
    }
    private static int lower(List<Integer> s, int x) {
        int a = 0, b = s.size();
        while (a < b) { int m = (a + b) >>> 1; if (s.get(m) < x) a = m + 1; else b = m; }
        return a;
    }

    // ------------------------------------------------------------------ usage

    public Map<String, Object> usage() {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ai.admin");
        return tx.execute(s -> {
            OffsetDateTime since = OffsetDateTime.now().minusDays(30);
            Map<String, Object> t = Rows.api(jdbc.sql("""
                SELECT count(*) AS requests, count(*) FILTER (WHERE generated_by = 'MODEL') AS by_model, count(*) FILTER (WHERE status = 'DEGRADED') AS degraded,
                       count(*) FILTER (WHERE status = 'NO_ANSWER') AS no_answer, coalesce(sum(redactions), 0) AS redactions, coalesce(round(avg(latency_ms)), 0) AS avg_latency_ms
                FROM ai.requests WHERE created_at >= :s""").param("s", since).query().singleRow());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("sinceDays", 30);
            out.put("totals", t);
            out.put("byTask", Rows.api(jdbc.sql("SELECT task, count(*) AS requests FROM ai.requests WHERE created_at >= :s GROUP BY task ORDER BY task").param("s", since).query().listOfRows()));
            out.put("recent", Rows.api(jdbc.sql("""
                SELECT r.id, r.task, r.entity, r.provider, r.generated_by, r.status, r.latency_ms, r.redactions, r.created_at,
                       (SELECT full_name FROM identity.users u WHERE u.id = r.user_id) AS user_name
                FROM ai.requests r ORDER BY created_at DESC LIMIT 20""").query().listOfRows()));
            return out;
        });
    }
}
