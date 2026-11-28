package com.crmji.support;

import com.crmji.audit.AuditService;
import com.crmji.integration.OutboxService;
import com.crmji.organization.SettingsService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import com.crmji.shared.TenantContext;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Helpdesk tickets and their SLA clock (SRS 5.10, 8.6, 13). Server-side rules: SLA targets come from the tenant's policy for the ticket's
 * priority and are measured in the tenant's support hours; the resolution clock pauses only in the statuses the tenant configured, and a
 * pause needs a reason; only the first public (non-internal) reply counts as a response; agents without {@code ticket.all} can touch only
 * tickets assigned to them (or unassigned ones they created) and may take an unassigned ticket; closed tickets are immutable.
 */
@Service
public class TicketService {
    public record TicketIn(String subject, String description, String priority, String channel, UUID categoryId, UUID queueId, UUID productId,
                           UUID accountId, UUID contactId, String requesterName, String requesterEmail, UUID assigneeId, Integer version) {}
    public record AssignIn(UUID assigneeId, UUID queueId, String reason) {}
    public record StatusIn(String status, String note, Integer version) {}
    public record ResolveIn(String resolution, String closureReason, Integer version) {}
    public record CommentIn(String body, Boolean internal, Boolean fromCustomer) {}
    public record FeedbackIn(Integer rating, String comment) {}

    static final Set<String> PRIORITIES = Set.of("LOW", "NORMAL", "HIGH", "URGENT");
    static final Set<String> CHANNELS = Set.of("CRM", "PORTAL", "EMAIL", "API", "PHONE");
    private static final Set<String> PAUSABLE = Set.of("PENDING_CUSTOMER", "ON_HOLD");
    private static final Map<String, Set<String>> NEXT = Map.of(
        "NEW", Set.of("OPEN"), "OPEN", Set.of("PENDING_CUSTOMER", "ON_HOLD"), "PENDING_CUSTOMER", Set.of("OPEN"), "ON_HOLD", Set.of("OPEN"),
        "RESOLVED", Set.of("OPEN", "CLOSED"), "CLOSED", Set.of());
    private static final String SCOPE = " AND (CAST(:all AS boolean) OR t.assignee_id = :me OR t.created_by = :me OR t.assignee_id IS NULL)";
    private static final String NAMES = """
        (SELECT x.name FROM support.categories x WHERE x.id = t.category_id) AS category_name,
        (SELECT x.name FROM support.queues x WHERE x.id = t.queue_id) AS queue_name,
        (SELECT x.name FROM catalog.products x WHERE x.id = t.product_id) AS product_name,
        (SELECT x.name FROM sales.accounts x WHERE x.id = t.account_id) AS account_name,
        (SELECT trim(coalesce(x.first_name, '') || ' ' || x.last_name) FROM sales.contacts x WHERE x.id = t.contact_id) AS contact_name,
        (SELECT x.full_name FROM identity.users x WHERE x.id = t.assignee_id) AS assignee_name""";

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final OutboxService outbox;
    private final SettingsService settings;
    public TicketService(JdbcClient jdbc, AuditService audit, OutboxService outbox, SettingsService settings) {
        this.jdbc = jdbc; this.audit = audit; this.outbox = outbox; this.settings = settings;
    }

    // ------------------------------------------------------------------ reads
    @Transactional(readOnly = true)
    public Map<String, Object> list(Map<String, String> q) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ticket.read");
        StringBuilder where = new StringBuilder(" WHERE 1 = 1" + SCOPE);
        Map<String, Object> prm = new HashMap<>();
        prm.put("all", p.has("ticket.all")); prm.put("me", p.userId());
        for (String f : List.of("status", "priority", "channel")) {
            String v = q.get(f);
            if (v != null && !v.isBlank()) { where.append(" AND t.").append(f).append(" = :").append(f); prm.put(f, v); }
        }
        for (String f : List.of("category_id", "queue_id", "account_id", "assignee_id", "contact_id")) {
            String v = q.get(Rows.camel(f));
            if (v != null && !v.isBlank()) { where.append(" AND t.").append(f).append(" = CAST(:").append(f).append(" AS uuid)"); prm.put(f, v); }
        }
        if ("true".equals(q.get("open"))) where.append(" AND t.status NOT IN ('RESOLVED','CLOSED')");
        if ("true".equals(q.get("mine"))) where.append(" AND t.assignee_id = :me");
        if ("true".equals(q.get("unassigned"))) where.append(" AND t.assignee_id IS NULL");
        if ("true".equals(q.get("breached"))) where.append(" AND (t.response_breached OR t.resolution_breached)");
        if ("true".equals(q.get("atRisk"))) where.append(" AND t.status NOT IN ('RESOLVED','CLOSED') AND NOT (t.response_breached OR t.resolution_breached) AND (t.response_warned OR t.resolution_warned)");
        if (q.get("q") != null && !q.get("q").isBlank()) {
            where.append(" AND (lower(t.number || ' ' || t.subject) LIKE :q OR lower(coalesce(t.requester_email, '')) LIKE :q OR lower(coalesce(t.requester_name, '')) LIKE :q)");
            prm.put("q", "%" + q.get("q").trim().toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        int size = Math.max(1, Math.min(200, parse(q.get("size"), 25))), page = Math.max(0, parse(q.get("page"), 0));
        String order = "dueAt".equals(q.get("sort")) ? "t.resolution_due_at ASC NULLS LAST, t.created_at DESC" : "t.created_at DESC, t.id";
        long total = jdbc.sql("SELECT count(*) FROM support.tickets t" + where).params(prm).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("SELECT t.*, " + NAMES + " FROM support.tickets t" + where + " ORDER BY " + order + " LIMIT " + size + " OFFSET " + (page * size))
            .params(prm).query().listOfRows();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) { Map<String, Object> m = new LinkedHashMap<>(Rows.api(r)); m.put("sla", sla(r)); items.add(m); }
        return Rows.pageOf(items, page, size, total);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(UUID id) { return view(visible(id, false)); }

    @Transactional(readOnly = true)
    public Map<String, Object> dashboard() {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ticket.read");
        boolean all = p.has("ticket.all");
        Map<String, Object> prm = Map.of("all", all, "me", p.userId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", all ? "ALL" : "OWN");
        Map<String, Object> s = jdbc.sql("""
            SELECT count(*) FILTER (WHERE status NOT IN ('RESOLVED','CLOSED')) AS open,
                   count(*) FILTER (WHERE status NOT IN ('RESOLVED','CLOSED') AND assignee_id IS NULL) AS unassigned,
                   count(*) FILTER (WHERE status NOT IN ('RESOLVED','CLOSED') AND (response_breached OR resolution_breached)) AS breached,
                   count(*) FILTER (WHERE status NOT IN ('RESOLVED','CLOSED') AND NOT (response_breached OR resolution_breached) AND (response_warned OR resolution_warned)) AS at_risk,
                   count(*) FILTER (WHERE resolved_at > now() - interval '30 days') AS resolved_30d,
                   round(avg(extract(epoch FROM first_response_at - created_at) / 60) FILTER (WHERE created_at > now() - interval '30 days' AND first_response_at IS NOT NULL)) AS avg_first_response_min,
                   round(avg(extract(epoch FROM resolved_at - created_at) / 3600) FILTER (WHERE resolved_at > now() - interval '30 days'), 1) AS avg_resolution_hours
            FROM support.tickets t WHERE 1 = 1""" + SCOPE).params(prm).query().singleRow();
        out.putAll(Rows.api(s));
        out.put("byStatus", Rows.api(jdbc.sql("SELECT status, count(*) AS count FROM support.tickets t WHERE 1 = 1" + SCOPE + " GROUP BY status ORDER BY status").params(prm).query().listOfRows()));
        out.put("byPriority", Rows.api(jdbc.sql("SELECT priority, count(*) AS count FROM support.tickets t WHERE status NOT IN ('RESOLVED','CLOSED')" + SCOPE + " GROUP BY priority ORDER BY priority").params(prm).query().listOfRows()));
        out.put("satisfaction", Rows.api(jdbc.sql("""
            SELECT round(avg(f.rating), 2) AS average, count(*) AS responses FROM support.customer_feedback f JOIN support.tickets t ON t.id = f.ticket_id
            WHERE 1 = 1""" + SCOPE).params(prm).query().singleRow()));
        if (all) out.put("backlogByAssignee", Rows.api(jdbc.sql("""
            SELECT coalesce(u.full_name, 'Unassigned') AS assignee, count(*) AS count FROM support.tickets t LEFT JOIN identity.users u ON u.id = t.assignee_id
            WHERE t.status NOT IN ('RESOLVED','CLOSED') GROUP BY 1 ORDER BY 2 DESC LIMIT 20""").query().listOfRows()));
        return out;
    }

    // ------------------------------------------------------------------ create / edit / delete
    @Transactional
    public Map<String, Object> create(TicketIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ticket.write");
        String subject = text(in.subject(), "subject", 300, true);
        String priority = in.priority() == null ? "NORMAL" : in.priority();
        if (!PRIORITIES.contains(priority)) throw ApiException.invalid("priority", "must be one of " + PRIORITIES);
        String channel = in.channel() == null ? "CRM" : in.channel();
        if (!CHANNELS.contains(channel)) throw ApiException.invalid("channel", "must be one of " + CHANNELS);
        String name = text(in.requesterName(), "requesterName", 200, false), email = text(in.requesterEmail(), "requesterEmail", 254, false);
        if (email != null && !email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) throw ApiException.invalid("requesterEmail", "must be a valid e-mail address");
        if (in.contactId() == null && name == null && email == null) throw ApiException.invalid("requesterName", "tell us who raised it: pick a contact or enter a name or e-mail");
        refs(in.categoryId(), in.queueId(), in.productId(), in.accountId(), in.contactId());
        if (in.assigneeId() != null) { p.need("ticket.all"); checkAgent(in.assigneeId()); }
        UUID id = UUID.randomUUID();
        Instant created = inst(jdbc.sql("""
            INSERT INTO support.tickets (id, tenant_id, number, subject, description, priority, channel, category_id, queue_id, product_id, account_id, contact_id,
              requester_name, requester_email, created_by, updated_by)
            VALUES (:id, platform.current_tenant(), :num, :s, :d, :pr, :ch, :cat, :q, :prod, :a, :c, :rn, :re, :me, :me) RETURNING created_at""")
            .param("id", id).param("num", String.format("T-%d-%05d", LocalDate.now().getYear(), nextNumber())).param("s", subject)
            .param("d", text(in.description(), "description", 8000, false)).param("pr", priority).param("ch", channel).param("cat", in.categoryId()).param("q", in.queueId())
            .param("prod", in.productId()).param("a", in.accountId()).param("c", in.contactId()).param("rn", name).param("re", email).param("me", p.userId())
            .query(java.sql.Timestamp.class).single());
        applySla(id, priority, created, 0, null);
        history(id, null, "NEW", "Ticket created via " + channel, p.userId());
        Map<String, Object> t = raw(id);
        audit.record("ticket.created", "ticket", id, null, summary(t));
        outbox.publish("ticket.created", "ticket", id, Map.of("id", id, "number", t.get("number"), "priority", priority));
        if (in.assigneeId() != null) applyAssignment(id, null, in.assigneeId(), null, "Assigned on creation", p.userId());
        return view(raw(id));
    }

    @Transactional
    public Map<String, Object> update(UUID id, TicketIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        Map<String, Object> t = visible(id, true);
        touch(p, t);
        if ("CLOSED".equals(t.get("status"))) throw ApiException.conflict("TICKET_CLOSED", "A closed ticket cannot be changed. Reopen it first.");
        checkVersion(t, in.version());
        Map<String, Object> before = summary(t);
        String priority = in.priority() == null ? (String) t.get("priority") : in.priority();
        if (!PRIORITIES.contains(priority)) throw ApiException.invalid("priority", "must be one of " + PRIORITIES);
        if (in.queueId() != null && !p.has("ticket.all")) throw ApiException.forbidden("Only a support manager can move a ticket between queues");
        refs(in.categoryId(), in.queueId(), in.productId(), in.accountId(), in.contactId());
        String email = in.requesterEmail() == null ? (String) t.get("requester_email") : text(in.requesterEmail(), "requesterEmail", 254, false);
        if (email != null && !email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) throw ApiException.invalid("requesterEmail", "must be a valid e-mail address");
        jdbc.sql("""
            UPDATE support.tickets SET subject = :s, description = :d, priority = :pr, category_id = :cat, queue_id = :q, product_id = :prod, account_id = :a, contact_id = :c,
              requester_name = :rn, requester_email = :re, version = version + 1, updated_at = now(), updated_by = :me WHERE id = :id""")
            .param("s", in.subject() == null ? t.get("subject") : text(in.subject(), "subject", 300, true))
            .param("d", in.description() == null ? t.get("description") : text(in.description(), "description", 8000, false)).param("pr", priority)
            .param("cat", in.categoryId() != null ? in.categoryId() : t.get("category_id")).param("q", in.queueId() != null ? in.queueId() : t.get("queue_id"))
            .param("prod", in.productId() != null ? in.productId() : t.get("product_id")).param("a", in.accountId() != null ? in.accountId() : t.get("account_id"))
            .param("c", in.contactId() != null ? in.contactId() : t.get("contact_id"))
            .param("rn", in.requesterName() == null ? t.get("requester_name") : text(in.requesterName(), "requesterName", 200, false)).param("re", email)
            .param("me", p.userId()).param("id", id).update();
        if (!priority.equals(t.get("priority"))) {
            applySla(id, priority, inst(t.get("created_at")), ((Number) t.get("sla_paused_minutes")).intValue(), t);
            audit.record("ticket.priority.changed", "ticket", id, Map.of("priority", t.get("priority")), Map.of("priority", priority));
            outbox.publish("ticket.priority.changed", "ticket", id, Map.of("id", id, "priority", priority));
        }
        Map<String, Object> after = raw(id);
        audit.record("ticket.updated", "ticket", id, before, summary(after));
        return view(after);
    }

    @Transactional
    public void delete(UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ticket.delete");
        Map<String, Object> t = visible(id, true);
        jdbc.sql("DELETE FROM support.tickets WHERE id = :id").param("id", id).update();
        audit.record("ticket.deleted", "ticket", id, summary(t), null);
    }

    // ------------------------------------------------------------------ workflow
    @Transactional
    public Map<String, Object> assign(UUID id, AssignIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ticket.write");
        Map<String, Object> t = visible(id, true);
        if ("CLOSED".equals(t.get("status"))) throw ApiException.conflict("TICKET_CLOSED", "A closed ticket cannot be assigned");
        boolean all = p.has("ticket.all");
        boolean takingIt = in.assigneeId() != null && in.assigneeId().equals(p.userId()) && t.get("assignee_id") == null && in.queueId() == null;
        if (!all && !takingIt) throw ApiException.forbidden("You can only take an unassigned ticket; a support manager assigns tickets to others");
        if (in.assigneeId() == null && in.queueId() == null) throw ApiException.invalid("assigneeId", "choose an agent or a queue");
        if (in.assigneeId() != null) checkAgent(in.assigneeId());
        if (in.queueId() != null) refs(null, in.queueId(), null, null, null);
        if (in.assigneeId() != null && in.assigneeId().equals(t.get("assignee_id")) && in.queueId() == null) throw ApiException.conflict("SAME_ASSIGNEE", "The ticket is already assigned to this agent");
        applyAssignment(id, (UUID) t.get("assignee_id"), in.assigneeId(), in.queueId(), text(in.reason(), "reason", 500, false), p.userId());
        return view(raw(id));
    }

    /** Assignment without authorisation: callers (the API above, the auto-assignment consumer) have already decided it is allowed. */
    void applyAssignment(UUID ticketId, UUID from, UUID to, UUID queue, String reason, UUID by) {
        Map<String, Object> t = jdbc.sql("SELECT status FROM support.tickets WHERE id = :id").param("id", ticketId).query().singleRow();
        boolean opens = to != null && "NEW".equals(t.get("status"));
        jdbc.sql("""
            UPDATE support.tickets SET assignee_id = COALESCE(CAST(:to AS uuid), assignee_id), queue_id = COALESCE(CAST(:q AS uuid), queue_id), status = CASE WHEN :opens THEN 'OPEN' ELSE status END,
              version = version + 1, updated_at = now() WHERE id = :id""")
            .param("to", to).param("q", queue).param("opens", opens).param("id", ticketId).update();
        jdbc.sql("INSERT INTO support.ticket_assignments (tenant_id, ticket_id, from_user, to_user, queue_id, reason, assigned_by) VALUES (platform.current_tenant(), :t, :f, :to, :q, :r, :by)")
            .param("t", ticketId).param("f", from).param("to", to).param("q", queue).param("r", reason).param("by", by).update();
        if (opens) history(ticketId, "NEW", "OPEN", "Assigned", by);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("assigneeId", to); d.put("queueId", queue); d.put("reason", reason);
        audit.record("ticket.assigned", "ticket", ticketId, d);
        outbox.publish("ticket.assigned", "ticket", ticketId, Map.of("id", ticketId, "assigneeId", String.valueOf(to)));
    }

    @Transactional
    public Map<String, Object> changeStatus(UUID id, StatusIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        Map<String, Object> t = visible(id, true);
        touch(p, t);
        String to = in.status();
        if (to == null) throw ApiException.invalid("status", "is required");
        if ("RESOLVED".equals(to)) throw ApiException.invalid("status", "use the resolve action: a resolution is required");
        checkVersion(t, in.version());
        String from = (String) t.get("status");
        boolean allowed = NEXT.getOrDefault(from, Set.of()).contains(to) || ("CLOSED".equals(from) && "OPEN".equals(to) && p.has("ticket.all"));
        if (!allowed) throw ApiException.conflict("INVALID_TRANSITION", "A ticket cannot go from " + from + " to " + to);
        String note = text(in.note(), "note", 2000, false);
        pauseOrResume(t, to, note);
        jdbc.sql("""
            UPDATE support.tickets SET status = :to, closed_at = CASE WHEN :to = 'CLOSED' THEN now() ELSE NULL END,
              resolved_at = CASE WHEN :from = 'RESOLVED' AND :to = 'OPEN' THEN NULL ELSE resolved_at END,
              version = version + 1, updated_at = now(), updated_by = :me WHERE id = :id""")
            .param("to", to).param("from", from).param("me", p.userId()).param("id", id).update();
        history(id, from, to, note, p.userId());
        audit.record("ticket.status.changed", "ticket", id, Map.of("status", from), Map.of("status", to, "note", String.valueOf(note)));
        outbox.publish("ticket.status.changed", "ticket", id, Map.of("id", id, "from", from, "to", to));
        return view(raw(id));
    }

    @Transactional
    public Map<String, Object> resolve(UUID id, ResolveIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        Map<String, Object> t = visible(id, true);
        touch(p, t);
        String from = (String) t.get("status");
        if (Set.of("RESOLVED", "CLOSED").contains(from)) throw ApiException.conflict("INVALID_TRANSITION", "The ticket is already " + from.toLowerCase());
        checkVersion(t, in.version());
        String resolution = text(in.resolution(), "resolution", 8000, true);
        String reason = text(in.closureReason(), "closureReason", 200, false);
        pauseOrResume(t, "RESOLVED", null);
        Instant now = Instant.now();
        boolean lateResponse = t.get("first_response_at") == null && t.get("response_due_at") != null && now.isAfter(inst(t.get("response_due_at")));
        boolean lateResolution = t.get("resolution_due_at") != null && now.isAfter(inst(t.get("resolution_due_at")));
        jdbc.sql("""
            UPDATE support.tickets SET status = 'RESOLVED', resolution = :r, closure_reason = :cr, resolved_at = now(), first_response_at = COALESCE(first_response_at, now()),
              response_breached = response_breached OR :lr, resolution_breached = resolution_breached OR :ls,
              version = version + 1, updated_at = now(), updated_by = :me WHERE id = :id""")
            .param("r", resolution).param("cr", reason).param("lr", lateResponse).param("ls", lateResolution).param("me", p.userId()).param("id", id).update();
        if (lateResolution) recordBreach(id, "RESOLUTION_BREACH", "Detected when the ticket was resolved");
        if (lateResponse) recordBreach(id, "RESPONSE_BREACH", "Detected when the ticket was resolved without an earlier reply");
        history(id, from, "RESOLVED", resolution, p.userId());
        audit.record("ticket.resolved", "ticket", id, Map.of("status", from), Map.of("status", "RESOLVED", "closureReason", String.valueOf(reason), "breachedSla", lateResolution));
        outbox.publish("ticket.resolved", "ticket", id, Map.of("id", id, "number", t.get("number"), "breachedSla", lateResolution));
        return view(raw(id));
    }

    @Transactional
    public Map<String, Object> comment(UUID id, CommentIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        Map<String, Object> t = visible(id, true);
        touch(p, t);
        String status = (String) t.get("status");
        if ("CLOSED".equals(status)) throw ApiException.conflict("TICKET_CLOSED", "A closed ticket cannot be commented on. Reopen it first.");
        String body = text(in.body(), "body", 8000, true);
        boolean internal = Boolean.TRUE.equals(in.internal()), customer = Boolean.TRUE.equals(in.fromCustomer());
        if (internal && customer) throw ApiException.invalid("internal", "a customer's message cannot be an internal note");
        jdbc.sql("INSERT INTO support.ticket_comments (tenant_id, ticket_id, body, internal, from_customer, author_id) VALUES (platform.current_tenant(), :t, :b, :i, :c, :a)")
            .param("t", id).param("b", body).param("i", internal).param("c", customer).param("a", p.userId()).update();
        String next = status;
        if (customer && Set.of("PENDING_CUSTOMER", "RESOLVED").contains(status)) {       // the customer replied: work resumes
            pauseOrResume(t, "OPEN", null);
            next = "OPEN";
            jdbc.sql("UPDATE support.tickets SET status = 'OPEN', resolved_at = NULL WHERE id = :id").param("id", id).update();
            history(id, status, "OPEN", "Customer replied", p.userId());
        }
        if (!internal && !customer && t.get("first_response_at") == null) {                // first public agent reply stops the response clock
            boolean late = t.get("response_due_at") != null && Instant.now().isAfter(inst(t.get("response_due_at")));
            jdbc.sql("UPDATE support.tickets SET first_response_at = now(), response_breached = response_breached OR :late, status = CASE WHEN status = 'NEW' THEN 'OPEN' ELSE status END WHERE id = :id")
                .param("late", late).param("id", id).update();
            if ("NEW".equals(next)) { history(id, "NEW", "OPEN", "First response", p.userId()); next = "OPEN"; }
            if (late) recordBreach(id, "RESPONSE_BREACH", "Detected at the first reply");
        }
        jdbc.sql("UPDATE support.tickets SET version = version + 1, updated_at = now(), updated_by = :me WHERE id = :id").param("me", p.userId()).param("id", id).update();
        audit.record("ticket.commented", "ticket", id, Map.of("internal", internal, "fromCustomer", customer, "length", body.length()));
        return view(raw(id));
    }

    @Transactional
    public Map<String, Object> feedback(UUID id, FeedbackIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        Map<String, Object> t = visible(id, true);
        touch(p, t);
        if (!Set.of("RESOLVED", "CLOSED").contains(t.get("status"))) throw ApiException.conflict("NOT_RESOLVED", "Feedback can be recorded once the ticket is resolved");
        if (in.rating() == null || in.rating() < 1 || in.rating() > 5) throw ApiException.invalid("rating", "must be between 1 and 5");
        int n = jdbc.sql("INSERT INTO support.customer_feedback (tenant_id, ticket_id, rating, comment, recorded_by) VALUES (platform.current_tenant(), :t, :r, :c, :u) ON CONFLICT (ticket_id) DO NOTHING")
            .param("t", id).param("r", in.rating()).param("c", text(in.comment(), "comment", 2000, false)).param("u", p.userId()).update();
        if (n == 0) throw ApiException.conflict("FEEDBACK_EXISTS", "Feedback was already recorded for this ticket");
        audit.record("ticket.feedback", "ticket", id, Map.of("rating", in.rating()));
        return view(raw(id));
    }

    // ------------------------------------------------------------------ SLA clock
    private BusinessCalendar calendar() {
        try {
            String tz = jdbc.sql("SELECT timezone FROM platform.tenants WHERE id = platform.current_tenant()").query(String.class).optional().orElse("Asia/Kolkata");
            return BusinessCalendar.of(tz, settings.getString("support.hours.start", "09:00"), settings.getString("support.hours.end", "18:00"), settings.getString("support.hours.days", "1,2,3,4,5"));
        } catch (RuntimeException e) {
            return BusinessCalendar.of("Asia/Kolkata", "09:00", "18:00", "1,2,3,4,5");
        }
    }
    private Instant plus(BusinessCalendar cal, boolean businessHours, Instant from, long minutes) {
        return businessHours ? cal.plusWorkingMinutes(from, minutes) : from.plus(Duration.ofMinutes(minutes));
    }
    private long elapsed(BusinessCalendar cal, boolean businessHours, Instant from, Instant to) {
        return businessHours ? cal.workingMinutesBetween(from, to) : Math.max(0, Duration.between(from, to).toMinutes());
    }

    /** (Re)computes the due and warning times from the policy for the priority, counting paused minutes against the resolution target. */
    void applySla(UUID ticketId, String priority, Instant created, int pausedMinutes, Map<String, Object> previous) {
        Map<String, Object> policy = jdbc.sql("SELECT * FROM support.sla_policies WHERE priority = :p AND active").param("p", priority).query().listOfRows().stream().findFirst().orElse(null);
        if (policy == null) {
            jdbc.sql("UPDATE support.tickets SET sla_policy_id = NULL, response_due_at = NULL, resolution_due_at = NULL, response_warn_at = NULL, resolution_warn_at = NULL WHERE id = :id").param("id", ticketId).update();
            return;
        }
        BusinessCalendar cal = calendar();
        boolean bh = (Boolean) policy.get("business_hours_only");
        int pct = ((Number) policy.get("warn_pct")).intValue();
        Instant respDue = plus(cal, bh, created, ((Number) policy.get("response_minutes")).longValue());
        Instant resolDue = plus(cal, bh, created, ((Number) policy.get("resolution_minutes")).longValue() + pausedMinutes);
        jdbc.sql("""
            UPDATE support.tickets SET sla_policy_id = :pol, response_due_at = :rd, resolution_due_at = :sd, response_warn_at = :rw, resolution_warn_at = :sw WHERE id = :id""")
            .param("pol", policy.get("id")).param("rd", java.sql.Timestamp.from(respDue)).param("sd", java.sql.Timestamp.from(resolDue))
            .param("rw", java.sql.Timestamp.from(created.plusSeconds(Duration.between(created, respDue).getSeconds() * pct / 100)))
            .param("sw", java.sql.Timestamp.from(created.plusSeconds(Duration.between(created, resolDue).getSeconds() * pct / 100))).param("id", ticketId).update();
    }

    /** Starts or ends an SLA pause according to the statuses the tenant configured. A pause needs a reason (SRS 8.6). */
    private void pauseOrResume(Map<String, Object> t, String to, String note) {
        Set<String> pausing = pauseStatuses();
        boolean paused = t.get("sla_paused_at") != null, willPause = pausing.contains(to);
        UUID id = (UUID) t.get("id");
        if (!paused && willPause) {
            if (note == null) throw ApiException.invalid("note", "is required: the SLA clock pauses in " + to.replace('_', ' ').toLowerCase() + ", say why");
            jdbc.sql("UPDATE support.tickets SET sla_paused_at = now() WHERE id = :id").param("id", id).update();
            jdbc.sql("INSERT INTO support.sla_pauses (tenant_id, ticket_id, paused_at, status, reason) VALUES (platform.current_tenant(), :t, now(), :s, :r)")
                .param("t", id).param("s", to).param("r", note).update();
        } else if (paused && !willPause) {
            Instant from = inst(t.get("sla_paused_at")), now = Instant.now();
            Map<String, Object> policy = t.get("sla_policy_id") == null ? null
                : jdbc.sql("SELECT business_hours_only FROM support.sla_policies WHERE id = :p").param("p", t.get("sla_policy_id")).query().singleRow();
            long minutes = policy == null ? 0 : elapsed(calendar(), (Boolean) policy.get("business_hours_only"), from, now);
            int total = ((Number) t.get("sla_paused_minutes")).intValue() + (int) minutes;
            jdbc.sql("UPDATE support.sla_pauses SET resumed_at = now(), counted_minutes = :m WHERE ticket_id = :t AND resumed_at IS NULL").param("m", (int) minutes).param("t", id).update();
            jdbc.sql("UPDATE support.tickets SET sla_paused_at = NULL, sla_paused_minutes = :m WHERE id = :id").param("m", total).param("id", id).update();
            if (policy != null) applySla(id, (String) t.get("priority"), inst(t.get("created_at")), total, t);
        }
    }

    private Set<String> pauseStatuses() {
        Set<String> s = new java.util.HashSet<>();
        for (String x : settings.getString("support.sla.pause_statuses", "PENDING_CUSTOMER,ON_HOLD").split(",")) if (PAUSABLE.contains(x.trim())) s.add(x.trim());
        return s;
    }

    void recordBreach(UUID ticketId, String kind, String detail) {
        jdbc.sql("INSERT INTO support.escalations (tenant_id, ticket_id, kind, level, detail) VALUES (platform.current_tenant(), :t, :k, 0, :d) ON CONFLICT (ticket_id, kind) DO NOTHING")
            .param("t", ticketId).param("k", kind).param("d", detail).update();
    }

    /** SLA status for display: OK, AT_RISK, BREACHED, PAUSED, MET, MET_LATE or NONE for each clock. */
    private Map<String, Object> sla(Map<String, Object> t) {
        Map<String, Object> out = new LinkedHashMap<>();
        Instant now = Instant.now();
        boolean open = !Set.of("RESOLVED", "CLOSED").contains(t.get("status"));
        out.put("response", clock(now, t.get("first_response_at"), t.get("response_due_at"), t.get("response_warn_at"), (Boolean) t.get("response_breached"), (Boolean) t.get("response_warned"), open && t.get("first_response_at") == null, false));
        out.put("resolution", clock(now, t.get("resolved_at"), t.get("resolution_due_at"), t.get("resolution_warn_at"), (Boolean) t.get("resolution_breached"), (Boolean) t.get("resolution_warned"), open, t.get("sla_paused_at") != null));
        out.put("pausedMinutes", t.get("sla_paused_minutes"));
        out.put("escalationLevel", t.get("escalation_level"));
        return out;
    }
    private Map<String, Object> clock(Instant now, Object doneAt, Object due, Object warn, boolean breached, boolean warned, boolean running, boolean paused) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dueAt", due == null ? null : inst(due).toString());
        String state;
        if (due == null) state = "NONE";
        else if (!running && doneAt != null) state = inst(doneAt).isAfter(inst(due)) || breached ? "MET_LATE" : "MET";
        else if (!running) state = breached ? "BREACHED" : "NONE";
        else if (paused) state = "PAUSED";
        else if (breached || now.isAfter(inst(due))) state = "BREACHED";
        else if (warned || (warn != null && !now.isBefore(inst(warn)))) state = "AT_RISK";
        else state = "OK";
        m.put("state", state);
        return m;
    }


    // ------------------------------------------------------------------ customer portal (called with a portal principal, never with a CRM user)
    /** A ticket raised by a customer in the portal. Unassigned, on the customer's own account and contact; the SLA clock starts like for any other ticket. */
    @Transactional
    public Map<String, Object> createFromPortal(UUID accountId, UUID contactId, String name, String email, String subject, String description, String priority) {
        String s = text(subject, "subject", 300, true);
        String pr = priority == null ? "NORMAL" : priority;
        if (!PRIORITIES.contains(pr) || "URGENT".equals(pr)) throw ApiException.invalid("priority", "must be LOW, NORMAL or HIGH");
        UUID id = UUID.randomUUID();
        Instant created = inst(jdbc.sql("""
            INSERT INTO support.tickets (id, tenant_id, number, subject, description, priority, channel, account_id, contact_id, requester_name, requester_email)
            VALUES (:id, platform.current_tenant(), :num, :s, :d, :pr, 'PORTAL', :a, :c, :rn, :re) RETURNING created_at""")
            .param("id", id).param("num", String.format("T-%d-%05d", LocalDate.now().getYear(), nextNumber())).param("s", s)
            .param("d", text(description, "description", 8000, false)).param("pr", pr).param("a", accountId).param("c", contactId).param("rn", name).param("re", email)
            .query(java.sql.Timestamp.class).single());
        applySla(id, pr, created, 0, null);
        history(id, null, "NEW", "Ticket created in the customer portal", null);
        Map<String, Object> t = raw(id);
        audit.record("ticket.created", "ticket", id, Map.of("channel", "PORTAL", "number", t.get("number")));
        outbox.publish("ticket.created", "ticket", id, Map.of("id", id, "number", t.get("number"), "priority", pr));
        return t;
    }

    /** A customer's reply: resumes the work if the ticket was waiting on them, exactly like an agent-recorded customer message. */
    @Transactional
    public void portalReply(UUID id, String body) {
        Map<String, Object> t = jdbc.sql("SELECT t.*, " + NAMES + " FROM support.tickets t WHERE t.id = :id FOR UPDATE OF t").param("id", id).query().singleRow();
        String status = (String) t.get("status");
        if ("CLOSED".equals(status)) throw ApiException.conflict("TICKET_CLOSED", "This ticket is closed. Open a new ticket if you still need help.");
        String text = text(body, "body", 8000, true);
        jdbc.sql("INSERT INTO support.ticket_comments (tenant_id, ticket_id, body, internal, from_customer) VALUES (platform.current_tenant(), :t, :b, false, true)").param("t", id).param("b", text).update();
        if (Set.of("PENDING_CUSTOMER", "RESOLVED").contains(status)) {
            pauseOrResume(t, "OPEN", null);
            jdbc.sql("UPDATE support.tickets SET status = 'OPEN', resolved_at = NULL WHERE id = :id").param("id", id).update();
            history(id, status, "OPEN", "Customer replied in the portal", null);
        }
        jdbc.sql("UPDATE support.tickets SET version = version + 1, updated_at = now() WHERE id = :id").param("id", id).update();
        audit.record("ticket.commented", "ticket", id, Map.of("fromCustomer", true, "channel", "PORTAL", "length", text.length()));
    }

    // ------------------------------------------------------------------ helpers
    private Map<String, Object> raw(UUID id) { return jdbc.sql("SELECT t.*, " + NAMES + " FROM support.tickets t WHERE t.id = :id").param("id", id).query().singleRow(); }

    private Map<String, Object> visible(UUID id, boolean lock) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("ticket.read");
        List<Map<String, Object>> r = jdbc.sql("SELECT t.*, " + NAMES + " FROM support.tickets t WHERE t.id = :id" + SCOPE + (lock ? " FOR UPDATE OF t" : ""))
            .param("id", id).param("all", p.has("ticket.all")).param("me", p.userId()).query().listOfRows();
        if (r.isEmpty()) throw ApiException.notFound("Ticket");
        return r.get(0);
    }

    private void touch(CrmPrincipal p, Map<String, Object> t) {
        p.need("ticket.write");
        boolean mine = p.userId().equals(t.get("assignee_id")) || (t.get("assignee_id") == null && p.userId().equals(t.get("created_by")));
        if (!p.has("ticket.all") && !mine) throw ApiException.forbidden("This ticket is assigned to someone else");
    }

    private void checkVersion(Map<String, Object> t, Integer v) {
        if (v != null && v != ((Number) t.get("version")).intValue()) throw ApiException.conflict("VERSION_CONFLICT", "The ticket was changed by someone else. Reload it and try again.");
    }

    private void checkAgent(UUID user) {
        long n = jdbc.sql("""
            SELECT count(*) FROM identity.users u WHERE u.id = :u AND u.status = 'ACTIVE' AND EXISTS (
              SELECT 1 FROM identity.user_roles ur JOIN identity.role_permissions rp ON rp.role_id = ur.role_id WHERE ur.user_id = u.id AND rp.permission_code = 'ticket.write')""")
            .param("u", user).query(Long.class).single();
        if (n == 0) throw ApiException.invalid("assigneeId", "must be an active user who can work on tickets");
    }

    private void refs(UUID category, UUID queue, UUID product, UUID account, UUID contact) {
        exists("support.categories", category, "categoryId", true); exists("support.queues", queue, "queueId", true);
        exists("catalog.products", product, "productId", false); exists("sales.accounts", account, "accountId", false);
        if (contact != null) {
            Map<String, Object> c = jdbc.sql("SELECT account_id FROM sales.contacts WHERE id = :c").param("c", contact).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.invalid("contactId", "does not exist"));
            if (account != null && c.get("account_id") != null && !c.get("account_id").equals(account)) throw ApiException.invalid("contactId", "belongs to a different account");
        }
    }
    private void exists(String table, UUID id, String field, boolean mustBeActive) {
        if (id == null) return;
        List<Map<String, Object>> r = jdbc.sql("SELECT * FROM " + table + " WHERE id = :i").param("i", id).query().listOfRows();
        if (r.isEmpty()) throw ApiException.invalid(field, "does not exist");
        if (mustBeActive && Boolean.FALSE.equals(r.get(0).get("active"))) throw ApiException.invalid(field, "is inactive");
    }

    private void history(UUID id, String from, String to, String note, UUID by) {
        jdbc.sql("INSERT INTO support.ticket_status_history (tenant_id, ticket_id, from_status, to_status, note, changed_by) VALUES (platform.current_tenant(), :t, :f, :to, :n, :by)")
            .param("t", id).param("f", from).param("to", to).param("n", note).param("by", by).update();
    }

    private int nextNumber() {
        return jdbc.sql("""
            INSERT INTO support.number_counters (tenant_id, year, last_value) VALUES (:t, :y, 1)
            ON CONFLICT (tenant_id, year) DO UPDATE SET last_value = support.number_counters.last_value + 1 RETURNING last_value""")
            .param("t", TenantContext.require()).param("y", LocalDate.now().getYear()).query(Integer.class).single();
    }

    private Map<String, Object> summary(Map<String, Object> t) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : List.of("number", "subject", "status", "priority", "channel", "category_id", "queue_id", "account_id", "contact_id", "assignee_id"))
            m.put(Rows.camel(k), t.get(k) == null ? null : String.valueOf(t.get(k)));
        return m;
    }

    private Map<String, Object> view(Map<String, Object> t) {
        UUID id = (UUID) t.get("id");
        Map<String, Object> out = new LinkedHashMap<>(Rows.api(t));
        out.put("sla", sla(t));
        out.put("comments", Rows.api(jdbc.sql("""
            SELECT c.*, (SELECT full_name FROM identity.users u WHERE u.id = c.author_id) AS author_name
            FROM support.ticket_comments c WHERE ticket_id = :t ORDER BY created_at, id""").param("t", id).query().listOfRows()));
        out.put("history", Rows.api(jdbc.sql("""
            SELECT h.*, (SELECT full_name FROM identity.users u WHERE u.id = h.changed_by) AS changed_by_name
            FROM support.ticket_status_history h WHERE ticket_id = :t ORDER BY changed_at, id""").param("t", id).query().listOfRows()));
        out.put("escalations", Rows.api(jdbc.sql("SELECT kind, level, detail, created_at FROM support.escalations WHERE ticket_id = :t ORDER BY created_at").param("t", id).query().listOfRows()));
        out.put("pauses", Rows.api(jdbc.sql("SELECT status, reason, paused_at, resumed_at, counted_minutes FROM support.sla_pauses WHERE ticket_id = :t ORDER BY paused_at").param("t", id).query().listOfRows()));
        out.put("feedback", jdbc.sql("SELECT rating, comment, created_at FROM support.customer_feedback WHERE ticket_id = :t").param("t", id).query().listOfRows().stream().findFirst().map(Rows::api).orElse(null));
        out.put("documents", Rows.api(jdbc.sql("SELECT id, name, content_type, size_bytes, created_at FROM documents.documents WHERE ticket_id = :t AND status = 'ACTIVE' ORDER BY created_at").param("t", id).query().listOfRows()));
        CrmPrincipal p = CrmPrincipal.require();
        out.put("canWork", p.has("ticket.write") && (p.has("ticket.all") || p.userId().equals(t.get("assignee_id")) || (t.get("assignee_id") == null && p.userId().equals(t.get("created_by")))));
        out.put("canTake", p.has("ticket.write") && t.get("assignee_id") == null && !"CLOSED".equals(t.get("status")));
        return out;
    }

    static String text(String s, String field, int max, boolean required) {
        String v = s == null || s.isBlank() ? null : s.trim();
        if (v == null && required) throw ApiException.invalid(field, "is required");
        if (v != null && v.length() > max) throw ApiException.invalid(field, "must be at most " + max + " characters");
        return v;
    }
    static Instant inst(Object o) {
        if (o instanceof java.sql.Timestamp ts) return ts.toInstant();
        if (o instanceof OffsetDateTime odt) return odt.toInstant();
        if (o instanceof Instant i) return i;
        throw new IllegalStateException("not a timestamp: " + o);
    }
    private static int parse(String s, int def) { try { return s == null ? def : Integer.parseInt(s); } catch (NumberFormatException e) { return def; } }
}
