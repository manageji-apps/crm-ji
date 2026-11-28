package com.crmji.quotes;

import com.crmji.audit.AuditService;
import com.crmji.integration.OutboxService;
import com.crmji.organization.SettingsService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.CrudService;
import com.crmji.shared.EntityRegistry;
import com.crmji.shared.Rows;
import com.crmji.shared.TenantContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Quotations and their approval workflow (SRS 5.6, 8.6, acceptance criterion 9).
 * <p>Rules enforced here, not in the UI: totals are always computed on the server; a quotation can only be edited while it is a
 * draft (or was rejected); once submitted its contents are frozen until it is recalled or revised, so what was approved is what is
 * sent; approval steps run in order and are decided by a user holding the step's role; the submitter cannot approve their own
 * quotation unless the tenant allows it; every transition is audited and published to the outbox.
 */
@Service
public class QuotationService {
    public record LineIn(UUID productId, String description, BigDecimal quantity, BigDecimal unitPrice, BigDecimal discountPct, BigDecimal taxRate) {}
    public record QuoteIn(String name, UUID opportunityId, UUID contactId, String currency, UUID priceBookId, LocalDate validUntil,
                          String terms, String notes, Integer version, List<LineIn> lines) {}
    public record Decision(String comment, Integer version) {}
    public record Reason(String reason) {}

    static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999999999.99");
    static final int MAX_LINES = 200;

    private final JdbcClient jdbc;
    private final CrudService crud;
    private final EntityRegistry reg;
    private final AuditService audit;
    private final OutboxService outbox;
    private final SettingsService settings;

    public QuotationService(JdbcClient jdbc, CrudService crud, EntityRegistry reg, AuditService audit, OutboxService outbox, SettingsService settings) {
        this.jdbc = jdbc; this.crud = crud; this.reg = reg; this.audit = audit; this.outbox = outbox; this.settings = settings;
    }

    // ------------------------------------------------------------------ reads
    @Transactional(readOnly = true)
    public Map<String, Object> list(Map<String, String> q) {
        CrmPrincipal p = CrmPrincipal.require();
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        Map<String, Object> prm = new HashMap<>();
        prm.put("me", p.userId());
        {
            where.append(" AND ((CAST(:read AS boolean) AND (CAST(:all AS boolean) OR t.owner_id = :me)) OR (CAST(:appr AS boolean) AND EXISTS (")
                .append("SELECT 1 FROM quotes.approval_requests r JOIN quotes.approval_steps s ON s.request_id = r.id ")
                .append("WHERE r.quotation_id = t.id AND s.approver_role IN (:roles))))");
            prm.put("read", p.has("quote.read")); prm.put("all", p.has("quote.all")); prm.put("appr", p.has("quote.approve")); prm.put("roles", rolesOrNone());
        }
        if (!p.has("quote.read") && !p.has("quote.approve")) throw new org.springframework.security.access.AccessDeniedException("Missing permission quote.read");
        for (String f : List.of("status", "opportunity_id", "account_id", "owner_id")) {
            String v = q.get(Rows.camel(f));
            if (v == null || v.isBlank()) continue;
            where.append(" AND t.").append(f).append(f.endsWith("_id") ? " = CAST(:" + f + " AS uuid)" : " = :" + f);
            prm.put(f, v);
        }
        if (q.get("q") != null && !q.get("q").isBlank()) { where.append(" AND (t.number ILIKE :q OR t.name ILIKE :q)"); prm.put("q", "%" + q.get("q").trim() + "%"); }
        int size = Math.max(1, Math.min(200, parse(q.get("size"), 25))), page = Math.max(0, parse(q.get("page"), 0));   // 0-based, like every other list
        long total = jdbc.sql("SELECT count(*) FROM quotes.quotations t" + where).params(prm).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("SELECT t.*, " + NAMES + " FROM quotes.quotations t" + where
            + " ORDER BY t.created_at DESC, t.id LIMIT " + size + " OFFSET " + (page * size)).params(prm).query().listOfRows();
        return Rows.pageOf(Rows.api(rows), page, size, total);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(UUID id) {
        Map<String, Object> q = visible(id, false);
        return view(q);
    }

    /** What the approval path would be if the quotation were submitted now (used by the UI to warn before submitting). */
    @Transactional(readOnly = true)
    public Map<String, Object> approvalPath(UUID id) {
        Map<String, Object> q = visible(id, false);
        List<Step> steps = path(q);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("required", !steps.isEmpty());
        out.put("steps", steps.stream().map(s -> Map.of("stepNo", s.no, "approverRole", s.role, "rule", s.rule)).toList());
        return out;
    }

    /** Steps the caller may decide right now. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> inbox() {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.approve");
        boolean self = settings.getBool("quote.approval.self_approval", false);
        List<Map<String, Object>> rows = jdbc.sql("""
            SELECT s.id AS step_id, s.step_no, s.approver_role, s.rule_name, q.id AS quotation_id, q.number, q.name, q.currency, q.total,
                   q.max_discount_pct, q.version, r.submitted_at, r.summary,
                   (SELECT a.name FROM sales.accounts a WHERE a.id = q.account_id) AS account_name,
                   (SELECT u.full_name FROM identity.users u WHERE u.id = r.submitted_by) AS submitted_by_name,
                   (SELECT count(*) FROM quotes.approval_steps x WHERE x.request_id = r.id) AS step_count
            FROM quotes.approval_steps s JOIN quotes.approval_requests r ON r.id = s.request_id JOIN quotes.quotations q ON q.id = r.quotation_id
            WHERE s.status = 'PENDING' AND r.status = 'PENDING' AND s.approver_role IN (:roles)
              AND (CAST(:self AS boolean) OR r.submitted_by <> :me)
              AND (CAST(:self AS boolean) OR NOT EXISTS (SELECT 1 FROM quotes.approval_steps d WHERE d.request_id = r.id AND d.decided_by = :me))
            ORDER BY r.submitted_at""").param("roles", rolesOrNone()).param("self", self).param("me", p.userId()).query().listOfRows();
        return Rows.api(rows);
    }

    // ------------------------------------------------------------------ create / edit / delete
    @Transactional
    public Map<String, Object> create(QuoteIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.write");
        if (in.name() == null || in.name().isBlank()) throw ApiException.invalid("name", "is required");
        if (in.name().length() > 200) throw ApiException.invalid("name", "must be at most 200 characters");
        if (in.opportunityId() == null) throw ApiException.invalid("opportunityId", "is required");
        Map<String, Object> opp = crud.load(reg.require("opportunities"), in.opportunityId(), false);   // 404 when not visible
        if (!"OPEN".equals(opp.get("status"))) throw ApiException.conflict("OPPORTUNITY_CLOSED", "Quotations can only be created for open opportunities");
        String currency = currency(in.currency() != null ? in.currency() : String.valueOf(opp.get("currency")).trim());
        checkContact(in.contactId(), (UUID) opp.get("account_id"));
        Calc calc = calculate(in.lines(), currency, in.priceBookId());
        UUID id = UUID.randomUUID();
        int number = nextNumber();
        jdbc.sql("""
            INSERT INTO quotes.quotations (id, tenant_id, number, name, opportunity_id, account_id, contact_id, currency, price_book_id, valid_until,
              subtotal, discount_total, tax_total, total, max_discount_pct, terms, notes, owner_id, created_by, updated_by)
            VALUES (:id, :t, :num, :n, :o, :a, :c, :cur, :pb, :vu, :sub, :dis, :tax, :tot, :mx, :terms, :notes, :me, :me, :me)""")
            .param("id", id).param("t", TenantContext.require()).param("num", String.format("Q-%d-%05d", LocalDate.now().getYear(), number))
            .param("n", in.name().trim()).param("o", in.opportunityId()).param("a", opp.get("account_id")).param("c", in.contactId())
            .param("cur", currency).param("pb", in.priceBookId()).param("vu", in.validUntil())
            .param("sub", calc.subtotal).param("dis", calc.discount).param("tax", calc.tax).param("tot", calc.total).param("mx", calc.maxDiscount)
            .param("terms", blank(in.terms())).param("notes", blank(in.notes())).param("me", p.userId()).update();
        insertLines(id, calc);
        Map<String, Object> created = view(raw(id));
        audit.record("quotation.created", "quotation", id, null, summary(created));
        outbox.publish("quotation.created", "quotation", id, Map.of("id", id));
        return created;
    }

    @Transactional
    public Map<String, Object> update(UUID id, QuoteIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.write");
        Map<String, Object> q = visible(id, true);
        requireOwnerOrAll(p, q);
        if (!List.of("DRAFT", "REJECTED").contains(q.get("status")))
            throw ApiException.conflict("QUOTATION_LOCKED", "A quotation can only be edited while it is a draft or after it was rejected. Recall or revise it first.");
        checkVersion(q, in.version());
        if (in.opportunityId() != null && !in.opportunityId().equals(q.get("opportunity_id"))) throw ApiException.invalid("opportunityId", "cannot be changed");
        if (in.name() != null && (in.name().isBlank() || in.name().length() > 200)) throw ApiException.invalid("name", "must be 1 to 200 characters");
        String currency = in.currency() != null ? currency(in.currency()) : ((String) q.get("currency")).trim();
        UUID priceBook = in.priceBookId() != null ? in.priceBookId() : (UUID) q.get("price_book_id");
        UUID contact = in.contactId() != null ? in.contactId() : (UUID) q.get("contact_id");
        checkContact(contact, (UUID) q.get("account_id"));
        List<LineIn> lines = in.lines() != null ? in.lines() : existingLines(id);
        Calc calc = calculate(lines, currency, priceBook);
        Map<String, Object> before = summary(view(q));
        jdbc.sql("""
            UPDATE quotes.quotations SET name = :n, contact_id = :c, currency = :cur, price_book_id = :pb, valid_until = :vu, terms = :terms, notes = :notes,
              subtotal = :sub, discount_total = :dis, tax_total = :tax, total = :tot, max_discount_pct = :mx, status = 'DRAFT',
              version = version + 1, updated_at = now(), updated_by = :me WHERE id = :id""")
            .param("n", in.name() != null ? in.name().trim() : q.get("name")).param("c", contact).param("cur", currency).param("pb", priceBook)
            .param("vu", in.validUntil() != null ? in.validUntil() : q.get("valid_until")).param("terms", in.terms() != null ? blank(in.terms()) : q.get("terms"))
            .param("notes", in.notes() != null ? blank(in.notes()) : q.get("notes"))
            .param("sub", calc.subtotal).param("dis", calc.discount).param("tax", calc.tax).param("tot", calc.total).param("mx", calc.maxDiscount)
            .param("me", p.userId()).param("id", id).update();
        jdbc.sql("DELETE FROM quotes.quotation_lines WHERE quotation_id = :q").param("q", id).update();
        insertLines(id, calc);   // lines are always rewritten so that currency / price-book changes reprice consistently
        Map<String, Object> after = view(raw(id));
        audit.record("quotation.updated", "quotation", id, before, summary(after));
        outbox.publish("quotation.updated", "quotation", id, Map.of("id", id));
        return after;
    }

    @Transactional
    public void delete(UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.delete");
        Map<String, Object> q = visible(id, true);
        requireOwnerOrAll(p, q);
        if (!"DRAFT".equals(q.get("status"))) throw ApiException.conflict("QUOTATION_LOCKED", "Only draft quotations can be deleted");
        Map<String, Object> before = summary(view(q));
        jdbc.sql("DELETE FROM quotes.quotations WHERE id = :id").param("id", id).update();
        audit.record("quotation.deleted", "quotation", id, before, null);
        outbox.publish("quotation.deleted", "quotation", id, Map.of("id", id));
    }

    // ------------------------------------------------------------------ approval workflow
    private record Step(int no, String role, String rule) {}

    @Transactional
    public Map<String, Object> submit(UUID id, Integer version) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.write");
        Map<String, Object> q = visible(id, true);
        requireOwnerOrAll(p, q);
        if (!List.of("DRAFT", "REJECTED").contains(q.get("status")))
            throw ApiException.conflict("INVALID_STATE", "Only a draft or rejected quotation can be submitted (current status: " + q.get("status") + ")");
        checkVersion(q, version);
        if (count("SELECT count(*) FROM quotes.quotation_lines WHERE quotation_id = :id", id) == 0) throw ApiException.invalid("lines", "add at least one line before submitting");
        if (q.get("valid_until") != null && ((java.sql.Date) q.get("valid_until")).toLocalDate().isBefore(LocalDate.now()))
            throw ApiException.invalid("validUntil", "is in the past");
        Map<String, Object> opp = jdbc.sql("SELECT status FROM sales.opportunities WHERE id = :o").param("o", q.get("opportunity_id")).query().singleRow();
        if (!"OPEN".equals(opp.get("status"))) throw ApiException.conflict("OPPORTUNITY_CLOSED", "The opportunity is closed");

        List<Step> steps = path(q);
        boolean self = settings.getBool("quote.approval.self_approval", false);
        for (Step s : steps) {
            long eligible = jdbc.sql("""
                SELECT count(*) FROM identity.users u WHERE u.status = 'ACTIVE' AND (CAST(:self AS boolean) OR u.id <> :me) AND EXISTS (
                  SELECT 1 FROM identity.user_roles ur JOIN identity.roles r ON r.id = ur.role_id JOIN identity.role_permissions rp ON rp.role_id = r.id
                  WHERE ur.user_id = u.id AND r.code = :role AND rp.permission_code = 'quote.approve')""")
                .param("self", self).param("me", p.userId()).param("role", s.role).query(Long.class).single();
            if (eligible == 0) throw ApiException.conflict("NO_APPROVER", "Nobody can approve step " + s.no + " (" + s.role + "): no other active user holds that role with the quote.approve permission. Ask an administrator to adjust the approval rules or roles.");
        }
        // earlier requests of this quotation are history; a new one starts here
        UUID req = UUID.randomUUID();
        int newVersion = ((Number) q.get("version")).intValue() + 1;
        jdbc.sql("""
            INSERT INTO quotes.approval_requests (id, tenant_id, quotation_id, status, quotation_total, quotation_version, max_discount_pct, submitted_by, summary, decided_at)
            VALUES (:id, :t, :q, :st, :tot, :ver, :mx, :me, :sum, CASE WHEN CAST(:st AS text) = 'APPROVED' THEN now() END)""")
            .param("id", req).param("t", TenantContext.require()).param("q", id).param("st", steps.isEmpty() ? "APPROVED" : "PENDING")
            .param("tot", q.get("total")).param("ver", newVersion).param("mx", q.get("max_discount_pct")).param("me", p.userId())
            .param("sum", steps.isEmpty() ? "No approval rule applies" : steps.size() + " approval step(s) required").update();
        for (Step s : steps)
            jdbc.sql("INSERT INTO quotes.approval_steps (tenant_id, request_id, step_no, approver_role, rule_name, status) VALUES (:t, :r, :n, :role, :rule, :st)")
                .param("t", TenantContext.require()).param("r", req).param("n", s.no).param("role", s.role).param("rule", s.rule).param("st", s.no == 1 ? "PENDING" : "WAITING").update();
        String status = steps.isEmpty() ? "APPROVED" : "PENDING_APPROVAL";
        jdbc.sql("""
            UPDATE quotes.quotations SET status = :st, submitted_at = now(), approved_at = CASE WHEN CAST(:st AS text) = 'APPROVED' THEN now() END,
              version = version + 1, updated_at = now(), updated_by = :me WHERE id = :id""")
            .param("st", status).param("me", p.userId()).param("id", id).update();
        audit.record("quotation.submitted", "quotation", id, Map.of("status", q.get("status")),
            Map.of("status", status, "total", q.get("total"), "maxDiscountPct", q.get("max_discount_pct"), "steps", steps.stream().map(s -> s.role).toList()));
        outbox.publish("quotation.submitted", "quotation", id, Map.of("id", id, "status", status, "number", q.get("number")));
        if (steps.isEmpty()) {
            audit.record("quotation.approved", "quotation", id, Map.of("automatic", true, "reason", "No approval rule applies"));
            outbox.publish("quotation.approved", "quotation", id, Map.of("id", id, "number", q.get("number"), "automatic", true));
        }
        return view(raw(id));
    }

    @Transactional
    public Map<String, Object> approve(UUID id, Decision d) { return decide(id, d, true); }
    @Transactional
    public Map<String, Object> reject(UUID id, Decision d) { return decide(id, d, false); }

    private Map<String, Object> decide(UUID id, Decision d, boolean approve) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.approve");
        String comment = d == null ? null : blank(d.comment());
        if (!approve && comment == null) throw ApiException.invalid("comment", "is required when rejecting");
        if (comment != null && comment.length() > 2000) throw ApiException.invalid("comment", "must be at most 2000 characters");
        Map<String, Object> q = visible(id, true);
        if (!"PENDING_APPROVAL".equals(q.get("status"))) throw ApiException.conflict("NOT_PENDING", "This quotation is not waiting for approval (status: " + q.get("status") + ")");
        Map<String, Object> req = jdbc.sql("SELECT * FROM quotes.approval_requests WHERE quotation_id = :q AND status = 'PENDING' FOR UPDATE").param("q", id).query().singleRow();
        Map<String, Object> step = jdbc.sql("SELECT * FROM quotes.approval_steps WHERE request_id = :r AND status = 'PENDING' ORDER BY step_no LIMIT 1")
            .param("r", req.get("id")).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.conflict("NOT_PENDING", "There is no step waiting for a decision"));
        if (d != null && d.version() != null && d.version() != ((Number) q.get("version")).intValue())
            throw ApiException.conflict("VERSION_CONFLICT", "The quotation changed since you opened it. Reload it and decide again.");
        if (!myRoles().contains((String) step.get("approver_role")))
            throw ApiException.forbidden("This step must be decided by someone with the role " + step.get("approver_role"));
        if (!settings.getBool("quote.approval.self_approval", false)) {
            if (p.userId().equals(req.get("submitted_by"))) throw ApiException.forbidden("You cannot approve a quotation you submitted");
            if (count("SELECT count(*) FROM quotes.approval_steps WHERE request_id = :id AND decided_by = :me", req.get("id"), p.userId()) > 0)
                throw ApiException.forbidden("You already decided another step of this approval; a different approver is required");
        }
        // integrity: what is being approved must be exactly what was submitted
        if (((Number) q.get("version")).intValue() != ((Number) req.get("quotation_version")).intValue()
            || ((BigDecimal) q.get("total")).compareTo((BigDecimal) req.get("quotation_total")) != 0)
            throw ApiException.conflict("QUOTATION_CHANGED", "The quotation no longer matches what was submitted for approval. Recall it and submit again.");

        jdbc.sql("UPDATE quotes.approval_steps SET status = :st, decided_by = :me, decided_at = now(), comment = :c WHERE id = :id")
            .param("st", approve ? "APPROVED" : "REJECTED").param("me", p.userId()).param("c", comment).param("id", step.get("id")).update();
        String outcome;
        if (!approve) {
            jdbc.sql("UPDATE quotes.approval_steps SET status = 'CANCELLED' WHERE request_id = :r AND status IN ('WAITING','PENDING')").param("r", req.get("id")).update();
            jdbc.sql("UPDATE quotes.approval_requests SET status = 'REJECTED', decided_at = now() WHERE id = :r").param("r", req.get("id")).update();
            jdbc.sql("UPDATE quotes.quotations SET status = 'REJECTED', updated_at = now(), updated_by = :me WHERE id = :id").param("me", p.userId()).param("id", id).update();
            outcome = "REJECTED";
        } else {
            int next = jdbc.sql("""
                UPDATE quotes.approval_steps SET status = 'PENDING' WHERE id = (SELECT id FROM quotes.approval_steps WHERE request_id = :r AND status = 'WAITING' ORDER BY step_no LIMIT 1)""")
                .param("r", req.get("id")).update();
            if (next == 0) {
                jdbc.sql("UPDATE quotes.approval_requests SET status = 'APPROVED', decided_at = now() WHERE id = :r").param("r", req.get("id")).update();
                jdbc.sql("UPDATE quotes.quotations SET status = 'APPROVED', approved_at = now(), updated_at = now(), updated_by = :me WHERE id = :id").param("me", p.userId()).param("id", id).update();
                outcome = "APPROVED";
            } else outcome = "STEP_APPROVED";
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("stepNo", step.get("step_no")); detail.put("role", step.get("approver_role")); detail.put("decision", approve ? "APPROVED" : "REJECTED");
        detail.put("comment", comment); detail.put("outcome", outcome); detail.put("total", q.get("total"));
        audit.record(approve ? "quotation.step.approved" : "quotation.rejected", "quotation", id, detail);
        if (outcome.equals("APPROVED") || outcome.equals("REJECTED")) {
            if (outcome.equals("APPROVED")) audit.record("quotation.approved", "quotation", id, Map.of("final", true, "steps", step.get("step_no")));
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("id", id); ev.put("number", q.get("number")); ev.put("comment", comment);
            outbox.publish("quotation." + outcome.toLowerCase(), "quotation", id, ev);
        }
        return view(raw(id));
    }

    @Transactional
    public Map<String, Object> recall(UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.write");
        Map<String, Object> q = visible(id, true);
        requireOwnerOrAll(p, q);
        if (!"PENDING_APPROVAL".equals(q.get("status"))) throw ApiException.conflict("INVALID_STATE", "Only a quotation waiting for approval can be recalled");
        jdbc.sql("UPDATE quotes.approval_steps SET status = 'CANCELLED' WHERE request_id IN (SELECT id FROM quotes.approval_requests WHERE quotation_id = :q AND status = 'PENDING') AND status IN ('WAITING','PENDING')").param("q", id).update();
        jdbc.sql("UPDATE quotes.approval_requests SET status = 'RECALLED', decided_at = now() WHERE quotation_id = :q AND status = 'PENDING'").param("q", id).update();
        move(id, "DRAFT", p, true);
        audit.record("quotation.recalled", "quotation", id, Map.of("from", "PENDING_APPROVAL"));
        outbox.publish("quotation.recalled", "quotation", id, Map.of("id", id));
        return view(raw(id));
    }

    /** Reopen an approved or sent quotation for changes. The earlier approval no longer applies, so it must be approved again. */
    @Transactional
    public Map<String, Object> revise(UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.write");
        Map<String, Object> q = visible(id, true);
        requireOwnerOrAll(p, q);
        if (!List.of("APPROVED", "SENT").contains(q.get("status"))) throw ApiException.conflict("INVALID_STATE", "Only an approved or sent quotation can be revised (current status: " + q.get("status") + ")");
        jdbc.sql("UPDATE quotes.approval_requests SET status = 'SUPERSEDED' WHERE quotation_id = :q AND status = 'APPROVED'").param("q", id).update();
        jdbc.sql("UPDATE quotes.quotations SET approved_at = NULL, sent_at = NULL WHERE id = :q").param("q", id).update();
        move(id, "DRAFT", p, true);
        audit.record("quotation.revised", "quotation", id, Map.of("from", q.get("status")));
        outbox.publish("quotation.revised", "quotation", id, Map.of("id", id));
        return view(raw(id));
    }

    // ------------------------------------------------------------------ customer-facing outcomes
    /** Records that the approved quotation was sent to the customer. (No e-mail is delivered by this system yet.) */
    @Transactional
    public Map<String, Object> send(UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.write");
        Map<String, Object> q = visible(id, true);
        requireOwnerOrAll(p, q);
        if (!"APPROVED".equals(q.get("status"))) throw ApiException.conflict("NOT_APPROVED", "A quotation can only be sent once it is approved (current status: " + q.get("status") + ")");
        if (q.get("valid_until") != null && ((java.sql.Date) q.get("valid_until")).toLocalDate().isBefore(LocalDate.now()))
            throw ApiException.conflict("EXPIRED", "The quotation's validity date has passed. Revise it first.");
        jdbc.sql("UPDATE quotes.quotations SET status = 'SENT', sent_at = now(), updated_at = now(), updated_by = :me WHERE id = :id").param("me", p.userId()).param("id", id).update();
        audit.record("quotation.sent", "quotation", id, Map.of("number", q.get("number"), "total", q.get("total")));
        outbox.publish("quotation.sent", "quotation", id, Map.of("id", id, "number", q.get("number")));
        return view(raw(id));
    }

    @Transactional
    public Map<String, Object> accept(UUID id) { return close(id, true, null); }
    @Transactional
    public Map<String, Object> decline(UUID id, String reason) { return close(id, false, reason); }

    private Map<String, Object> close(UUID id, boolean accepted, String reason) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("quote.write");
        Map<String, Object> q = visible(id, true);
        requireOwnerOrAll(p, q);
        if (!"SENT".equals(q.get("status"))) throw ApiException.conflict("INVALID_STATE", "Only a sent quotation can be " + (accepted ? "accepted" : "declined") + " (current status: " + q.get("status") + ")");
        if (!accepted && blank(reason) == null) throw ApiException.invalid("reason", "is required when declining");
        jdbc.sql("UPDATE quotes.quotations SET status = :st, closed_at = now(), decline_reason = :r, updated_at = now(), updated_by = :me WHERE id = :id")
            .param("st", accepted ? "ACCEPTED" : "DECLINED").param("r", accepted ? null : blank(reason)).param("me", p.userId()).param("id", id).update();
        String ev = accepted ? "quotation.accepted" : "quotation.declined";
        audit.record(ev, "quotation", id, Map.of("number", q.get("number"), "total", q.get("total")));
        outbox.publish(ev, "quotation", id, Map.of("id", id, "number", q.get("number")));
        return view(raw(id));
    }

    // ------------------------------------------------------------------ approval path evaluation
    /** Applies every active rule whose conditions hold, merges their steps by rule priority, asks each role once. */
    private List<Step> path(Map<String, Object> q) {
        List<Map<String, Object>> rules = jdbc.sql("""
            SELECT r.id, r.name FROM quotes.approval_rules r
            WHERE r.active AND (r.currency IS NULL OR r.currency = CAST(:cur AS char(3)))
              AND (r.min_total IS NULL OR CAST(:tot AS numeric) >= r.min_total)
              AND (r.min_discount_pct IS NULL OR CAST(:mx AS numeric) >= r.min_discount_pct)
            ORDER BY r.priority, r.name""").param("cur", q.get("currency")).param("tot", q.get("total")).param("mx", q.get("max_discount_pct")).query().listOfRows();
        List<Step> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Map<String, Object> r : rules)
            for (Map<String, Object> s : jdbc.sql("SELECT approver_role FROM quotes.approval_rule_steps WHERE rule_id = :r ORDER BY step_no").param("r", r.get("id")).query().listOfRows()) {
                String role = (String) s.get("approver_role");
                if (seen.add(role)) out.add(new Step(out.size() + 1, role, (String) r.get("name")));
            }
        return out;
    }

    // ------------------------------------------------------------------ calculation
    private static final class Calc {
        final List<Map<String, Object>> lines = new ArrayList<>();
        BigDecimal subtotal = BigDecimal.ZERO, discount = BigDecimal.ZERO, tax = BigDecimal.ZERO, total = BigDecimal.ZERO, maxDiscount = BigDecimal.ZERO;
    }

    private Calc calculate(List<LineIn> in, String currency, UUID priceBookId) {
        List<LineIn> lines = in == null ? List.of() : in;
        if (lines.size() > MAX_LINES) throw ApiException.invalid("lines", "at most " + MAX_LINES + " lines are allowed");
        if (priceBookId != null) {
            Map<String, Object> pb = jdbc.sql("SELECT currency, active FROM catalog.price_books WHERE id = :id").param("id", priceBookId).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.invalid("priceBookId", "does not exist"));
            if (!(Boolean) pb.get("active")) throw ApiException.invalid("priceBookId", "is inactive");
            if (!currency.equals(String.valueOf(pb.get("currency")).trim())) throw ApiException.invalid("priceBookId", "is in " + String.valueOf(pb.get("currency")).trim() + " but the quotation is in " + currency);
        }
        Calc c = new Calc();
        int pos = 1;
        for (LineIn l : lines) {
            String f = "lines[" + (pos - 1) + "]";
            if (l == null) throw ApiException.invalid(f, "is empty");
            String desc = blank(l.description());
            BigDecimal unit = l.unitPrice(), taxRate = l.taxRate();
            Map<String, Object> product = null;
            if (l.productId() != null) {
                product = jdbc.sql("SELECT * FROM catalog.products WHERE id = :id").param("id", l.productId()).query().listOfRows().stream().findFirst()
                    .orElseThrow(() -> ApiException.invalid(f + ".productId", "does not exist"));
                if (!(Boolean) product.get("active")) throw ApiException.invalid(f + ".productId", "is inactive");
                if (desc == null) desc = (String) product.get("name");
                if (taxRate == null) taxRate = (BigDecimal) product.get("tax_rate");
                if (unit == null) {
                    unit = priceBookId == null ? null : jdbc.sql("SELECT unit_price FROM catalog.price_book_entries WHERE price_book_id = :b AND product_id = :p")
                        .param("b", priceBookId).param("p", l.productId()).query(BigDecimal.class).optional().orElse(null);
                    if (unit == null) {
                        if (!currency.equals(String.valueOf(product.get("currency")).trim()))
                            throw ApiException.invalid(f + ".unitPrice", "the product is priced in " + String.valueOf(product.get("currency")).trim() + "; enter a price or use a price book in " + currency);
                        unit = (BigDecimal) product.get("unit_price");
                    }
                }
            }
            if (desc == null) throw ApiException.invalid(f + ".description", "is required");
            if (desc.length() > 500) throw ApiException.invalid(f + ".description", "must be at most 500 characters");
            if (unit == null) throw ApiException.invalid(f + ".unitPrice", "is required");
            BigDecimal qty = l.quantity();
            if (qty == null || qty.signum() <= 0) throw ApiException.invalid(f + ".quantity", "must be greater than zero");
            if (qty.compareTo(new BigDecimal("999999999")) > 0) throw ApiException.invalid(f + ".quantity", "is too large");
            if (unit.signum() < 0 || unit.compareTo(MAX_AMOUNT) > 0) throw ApiException.invalid(f + ".unitPrice", "must be between 0 and " + MAX_AMOUNT);
            BigDecimal disc = l.discountPct() == null ? BigDecimal.ZERO : l.discountPct();
            if (disc.signum() < 0 || disc.compareTo(HUNDRED) > 0) throw ApiException.invalid(f + ".discountPct", "must be between 0 and 100");
            if (taxRate == null) taxRate = BigDecimal.ZERO;
            if (taxRate.signum() < 0 || taxRate.compareTo(HUNDRED) > 0) throw ApiException.invalid(f + ".taxRate", "must be between 0 and 100");
            unit = unit.setScale(2, RoundingMode.HALF_UP); qty = qty.setScale(3, RoundingMode.HALF_UP);
            disc = disc.setScale(2, RoundingMode.HALF_UP); taxRate = taxRate.setScale(2, RoundingMode.HALF_UP);

            BigDecimal gross = qty.multiply(unit).setScale(2, RoundingMode.HALF_UP);
            if (gross.compareTo(MAX_AMOUNT) > 0) throw ApiException.invalid(f, "line amount is too large");
            BigDecimal discount = gross.multiply(disc).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            BigDecimal net = gross.subtract(discount);
            BigDecimal tax = net.multiply(taxRate).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("position", pos++); m.put("product_id", l.productId()); m.put("description", desc); m.put("quantity", qty); m.put("unit_price", unit);
            m.put("discount_pct", disc); m.put("tax_rate", taxRate); m.put("discount_amount", discount); m.put("net_amount", net); m.put("tax_amount", tax);
            m.put("line_total", net.add(tax)); m.put("gross", gross);
            c.lines.add(m);
            c.subtotal = c.subtotal.add(gross); c.discount = c.discount.add(discount); c.tax = c.tax.add(tax);
            if (disc.compareTo(c.maxDiscount) > 0) c.maxDiscount = disc;
        }
        c.total = c.subtotal.subtract(c.discount).add(c.tax);
        if (c.subtotal.compareTo(MAX_AMOUNT) > 0 || c.total.compareTo(MAX_AMOUNT) > 0) throw ApiException.invalid("lines", "the quotation total is too large");
        return c;
    }

    private void insertLines(UUID id, Calc c) {
        for (Map<String, Object> m : c.lines)
            jdbc.sql("""
                INSERT INTO quotes.quotation_lines (tenant_id, quotation_id, position, product_id, description, quantity, unit_price, discount_pct, tax_rate,
                  discount_amount, net_amount, tax_amount, line_total)
                VALUES (:t, :q, :pos, :p, :d, :qty, :u, :dp, :tr, :da, :na, :ta, :lt)""")
                .param("t", TenantContext.require()).param("q", id).param("pos", m.get("position")).param("p", m.get("product_id")).param("d", m.get("description"))
                .param("qty", m.get("quantity")).param("u", m.get("unit_price")).param("dp", m.get("discount_pct")).param("tr", m.get("tax_rate"))
                .param("da", m.get("discount_amount")).param("na", m.get("net_amount")).param("ta", m.get("tax_amount")).param("lt", m.get("line_total")).update();
    }

    private List<LineIn> existingLines(UUID id) {
        return jdbc.sql("SELECT * FROM quotes.quotation_lines WHERE quotation_id = :q ORDER BY position").param("q", id).query().listOfRows().stream()
            .map(r -> new LineIn((UUID) r.get("product_id"), (String) r.get("description"), (BigDecimal) r.get("quantity"), (BigDecimal) r.get("unit_price"),
                (BigDecimal) r.get("discount_pct"), (BigDecimal) r.get("tax_rate"))).toList();
    }

    // ------------------------------------------------------------------ helpers
    private static final String NAMES = """
        (SELECT u.full_name FROM identity.users u WHERE u.id = t.owner_id) AS owner_name,
        (SELECT a.name FROM sales.accounts a WHERE a.id = t.account_id) AS account_name,
        (SELECT o.name FROM sales.opportunities o WHERE o.id = t.opportunity_id) AS opportunity_name""";

    private Map<String, Object> raw(UUID id) { return jdbc.sql("SELECT t.*, " + NAMES + " FROM quotes.quotations t WHERE t.id = :id").param("id", id).query().singleRow(); }

    /** The quotation if the caller may see it (404 otherwise, so existence is not disclosed). */
    private Map<String, Object> visible(UUID id, boolean lock) {
        CrmPrincipal p = CrmPrincipal.require();
        if (!p.has("quote.read") && !p.has("quote.approve") && !p.has("quote.write")) throw new org.springframework.security.access.AccessDeniedException("Missing permission quote.read");
        List<Map<String, Object>> r = jdbc.sql("SELECT t.*, " + NAMES + " FROM quotes.quotations t WHERE t.id = :id" + (lock ? " FOR UPDATE OF t" : "")).param("id", id).query().listOfRows();
        if (r.isEmpty()) throw ApiException.notFound("Quotation");
        Map<String, Object> q = r.get(0);
        boolean own = (p.has("quote.read") || p.has("quote.write")) && (p.has("quote.all") || p.userId().equals(q.get("owner_id")));
        boolean approver = p.has("quote.approve") && count("""
            SELECT count(*) FROM quotes.approval_requests r JOIN quotes.approval_steps s ON s.request_id = r.id
            WHERE r.quotation_id = :id AND s.approver_role IN (:roles)""", Map.of("id", id, "roles", rolesOrNone())) > 0;
        if (!own && !approver) throw ApiException.notFound("Quotation");
        return q;
    }

    private void requireOwnerOrAll(CrmPrincipal p, Map<String, Object> q) {
        if (!p.has("quote.all") && !p.userId().equals(q.get("owner_id"))) throw ApiException.forbidden("Only the quotation's owner can do this");
    }

    private void checkVersion(Map<String, Object> q, Integer version) {
        if (version == null) throw ApiException.invalid("version", "is required");
        if (version != ((Number) q.get("version")).intValue()) throw ApiException.conflict("VERSION_CONFLICT", "The record was changed by someone else. Reload it and try again.");
    }

    private void checkContact(UUID contactId, UUID accountId) {
        if (contactId == null) return;
        Map<String, Object> c = jdbc.sql("SELECT account_id FROM sales.contacts WHERE id = :c").param("c", contactId).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.invalid("contactId", "does not exist"));
        if (c.get("account_id") != null && !c.get("account_id").equals(accountId)) throw ApiException.invalid("contactId", "belongs to a different account");
    }

    private void move(UUID id, String status, CrmPrincipal p, boolean bump) {
        jdbc.sql("UPDATE quotes.quotations SET status = :s, version = version + :b, updated_at = now(), updated_by = :me WHERE id = :id")
            .param("s", status).param("b", bump ? 1 : 0).param("me", p.userId()).param("id", id).update();
    }

    private int nextNumber() {
        return jdbc.sql("""
            INSERT INTO quotes.number_counters (tenant_id, year, last_value) VALUES (:t, :y, 1)
            ON CONFLICT (tenant_id, year) DO UPDATE SET last_value = quotes.number_counters.last_value + 1 RETURNING last_value""")
            .param("t", TenantContext.require()).param("y", LocalDate.now().getYear()).query(Integer.class).single();
    }

    private List<String> myRoles() {
        return jdbc.sql("SELECT r.code FROM identity.user_roles ur JOIN identity.roles r ON r.id = ur.role_id WHERE ur.user_id = :u")
            .param("u", CrmPrincipal.require().userId()).query(String.class).list();
    }
    private List<String> rolesOrNone() { List<String> r = myRoles(); return r.isEmpty() ? List.of("-") : r; }

    private long count(String sql, Object... params) {
        var s = jdbc.sql(sql);
        if (params.length == 1) s = s.param("id", params[0]);
        else if (params.length == 2) s = s.param("id", params[0]).param("me", params[1]);
        return s.query(Long.class).single();
    }
    private long count(String sql, Map<String, Object> params) { return jdbc.sql(sql).params(params).query(Long.class).single(); }

    private static String blank(String s) { return s == null || s.isBlank() ? null : s.trim(); }
    private static String currency(String c) {
        if (c == null || !c.trim().matches("[A-Za-z]{3}")) throw ApiException.invalid("currency", "must be a 3-letter code");
        return c.trim().toUpperCase();
    }
    private static int parse(String s, int def) { try { return s == null ? def : Integer.parseInt(s); } catch (NumberFormatException e) { return def; } }

    private Map<String, Object> summary(Map<String, Object> v) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : List.of("number", "name", "status", "currency", "subtotal", "discountTotal", "taxTotal", "total", "maxDiscountPct", "validUntil")) m.put(k, v.get(k));
        Object lines = v.get("lines");
        m.put("lineCount", lines instanceof List<?> l ? l.size() : 0);
        return m;
    }

    /** Quotation with its lines and approval history, in API (camelCase) form, plus whether the caller can decide the current step. */
    private Map<String, Object> view(Map<String, Object> q) {
        CrmPrincipal p = CrmPrincipal.require();
        UUID id = (UUID) q.get("id");
        Map<String, Object> out = new LinkedHashMap<>(Rows.api(q));
        out.put("lines", Rows.api(jdbc.sql("SELECT l.*, (SELECT sku FROM catalog.products x WHERE x.id = l.product_id) AS sku FROM quotes.quotation_lines l WHERE quotation_id = :q ORDER BY position")
            .param("q", id).query().listOfRows()));
        List<Map<String, Object>> approvals = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
            SELECT r.*, (SELECT full_name FROM identity.users u WHERE u.id = r.submitted_by) AS submitted_by_name
            FROM quotes.approval_requests r WHERE quotation_id = :q ORDER BY submitted_at DESC""").param("q", id).query().listOfRows()) {
            Map<String, Object> a = new LinkedHashMap<>(Rows.api(r));
            a.put("steps", Rows.api(jdbc.sql("""
                SELECT s.*, (SELECT full_name FROM identity.users u WHERE u.id = s.decided_by) AS decided_by_name
                FROM quotes.approval_steps s WHERE request_id = :r ORDER BY step_no""").param("r", r.get("id")).query().listOfRows()));
            approvals.add(a);
        }
        out.put("approvals", approvals);
        boolean myTurn = false;
        if ("PENDING_APPROVAL".equals(q.get("status")) && p.has("quote.approve") && !approvals.isEmpty()) {
            Map<String, Object> cur = approvals.get(0);
            boolean self = settings.getBool("quote.approval.self_approval", false);
            for (Object o : (List<?>) cur.get("steps")) {
                @SuppressWarnings("unchecked") Map<String, Object> s = (Map<String, Object>) o;
                if (!"PENDING".equals(s.get("status"))) continue;
                boolean mine = myRoles().contains((String) s.get("approverRole"));
                boolean submitter = p.userId().equals(UUID.fromString(String.valueOf(cur.get("submittedBy"))));
                boolean decidedBefore = ((List<?>) cur.get("steps")).stream().anyMatch(x -> p.userId().toString().equals(String.valueOf(((Map<?, ?>) x).get("decidedBy"))));
                myTurn = mine && (self || (!submitter && !decidedBefore));
                break;
            }
        }
        out.put("canDecide", myTurn);
        return out;
    }
}
