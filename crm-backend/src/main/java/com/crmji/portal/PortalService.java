package com.crmji.portal;

import com.crmji.audit.AuditService;
import com.crmji.auth.AuthService;
import com.crmji.documents.PdfService;
import com.crmji.documents.SignatureService;
import com.crmji.enterprise.ChatService;
import com.crmji.integration.OutboxService;
import com.crmji.quotes.QuotationService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Customer self-service (SRS 5.x portal): a customer signs in with their own credentials and sees only their company's tickets, quotations, contracts and orders.
 * Every query is bound to the account of the signed-in portal user, taken from the server-side membership record, never from the request. Internal notes,
 * owners, SLA internals and drafts are not exposed. Staff invite and deactivate portal users with {@code portal.manage}.
 */
@Service
public class PortalService {
    public record Invite(UUID contactId) {}
    public record TicketIn(String subject, String description, String priority) {}
    public record SignIn(String signedBy, Boolean agree, String signatureImage) {}
    public record Feedback(Integer rating, String comment) {}

    private static final List<String> QUOTE_VISIBLE = List.of("SENT", "ACCEPTED", "DECLINED");
    private static final List<String> CONTRACT_VISIBLE = List.of("APPROVED", "SIGNED", "ACTIVE", "EXPIRED", "TERMINATED", "RENEWED");

    private final JdbcClient jdbc;
    private final AuthService auth;
    private final AuditService audit;
    private final OutboxService outbox;
    private final com.crmji.support.TicketService tickets;
    private final QuotationService quotes;
    private final SignatureService signatures;
    private final PdfService pdf;
    private final ChatService chat;

    public PortalService(JdbcClient jdbc, AuthService auth, AuditService audit, OutboxService outbox, com.crmji.support.TicketService tickets, QuotationService quotes,
                         SignatureService signatures, PdfService pdf, ChatService chat) {
        this.jdbc = jdbc; this.auth = auth; this.audit = audit; this.outbox = outbox; this.tickets = tickets; this.quotes = quotes; this.signatures = signatures; this.pdf = pdf; this.chat = chat;
    }

    // ------------------------------------------------------------------ staff side
    @Transactional
    public Map<String, Object> invite(UUID contactId) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("portal.manage");
        Map<String, Object> c = jdbc.sql("SELECT * FROM sales.contacts WHERE id = :id").param("id", contactId).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Contact"));
        String email = (String) c.get("email");
        if (email == null || email.isBlank()) throw ApiException.invalid("contactId", "the contact has no e-mail address to invite");
        if (c.get("account_id") == null) throw ApiException.invalid("contactId", "the contact is not linked to an account");
        if (Boolean.TRUE.equals(c.get("opt_out"))) throw ApiException.conflict("CONTACT_OPTED_OUT", "The contact has opted out of communication");
        if (jdbc.sql("SELECT count(*) FROM portal.users WHERE contact_id = :c").param("c", contactId).query(Integer.class).single() > 0)
            throw ApiException.conflict("ALREADY_INVITED", "This contact already has a portal account. Deactivate it first to invite again.");
        UUID subject = UUID.randomUUID(), id = UUID.randomUUID();
        String name = ((c.get("first_name") == null ? "" : c.get("first_name") + " ") + c.get("last_name")).trim();
        String token;
        try { token = auth.createInvitation(subject, email); }
        catch (DuplicateKeyException e) { throw ApiException.conflict("DUPLICATE", "This e-mail address already has an account"); }
        jdbc.sql("""
            INSERT INTO portal.users (id, tenant_id, contact_id, account_id, idp_subject, email, full_name, created_by, updated_by)
            VALUES (:id, platform.current_tenant(), :c, :a, :s, :e, :n, :me, :me)""")
            .param("id", id).param("c", contactId).param("a", c.get("account_id")).param("s", subject).param("e", email.trim()).param("n", name).param("me", p.userId()).update();
        audit.record("portal_user.invited", "portal_user", id, Map.of("contactId", contactId, "email", email));
        Map<String, Object> out = new LinkedHashMap<>(Rows.api(jdbc.sql("SELECT id, contact_id, account_id, email, full_name, status, created_at FROM portal.users WHERE id = :id").param("id", id).query().singleRow()));
        out.put("inviteToken", token);   // shown once; deliver it to the customer with the portal address
        return out;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> users() {
        CrmPrincipal.require().need("portal.manage");
        return Rows.api(jdbc.sql("""
            SELECT u.id, u.contact_id, u.account_id, u.email, u.full_name, u.status, u.created_at, (SELECT name FROM sales.accounts a WHERE a.id = u.account_id) AS account_name
            FROM portal.users u ORDER BY u.created_at DESC LIMIT 500""").query().listOfRows());
    }

    @Transactional
    public Map<String, Object> deactivate(UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("portal.manage");
        Map<String, Object> u = jdbc.sql("SELECT idp_subject FROM portal.users WHERE id = :id").param("id", id).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Portal user"));
        jdbc.sql("UPDATE portal.users SET status = 'DEACTIVATED', updated_at = now(), updated_by = :me WHERE id = :id").param("me", p.userId()).param("id", id).update();
        auth.revokeAll((UUID) u.get("idp_subject"));
        audit.record("portal_user.deactivated", "portal_user", id, Map.of());
        return Map.of("id", id, "status", "DEACTIVATED");
    }

    // ------------------------------------------------------------------ customer side
    private record Me(UUID portalUserId, UUID contactId, UUID accountId, String email, String name) {}
    private Me me() {
        CrmPrincipal p = CrmPrincipal.require();
        if (!p.isPortal()) throw ApiException.forbidden("This area is for customer accounts");
        Map<String, Object> u = jdbc.sql("SELECT contact_id, account_id FROM portal.users WHERE id = :id AND status = 'ACTIVE'").param("id", p.userId()).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.forbidden("This portal account is not active"));
        return new Me(p.userId(), (UUID) u.get("contact_id"), (UUID) u.get("account_id"), p.email(), p.name());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> profile() {
        Me m = me();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", m.name()); out.put("email", m.email());
        out.put("account", Rows.api(jdbc.sql("SELECT id, name FROM sales.accounts WHERE id = :a").param("a", m.accountId()).query().singleRow()));
        out.put("organization", jdbc.sql("SELECT name FROM platform.tenants").query(String.class).single());
        return out;
    }

    // ---- tickets
    private static final String TICKET_COLS = "t.id, t.number, t.subject, t.description, t.status, t.priority, t.created_at, t.updated_at, t.resolved_at, t.resolution, t.response_due_at, t.resolution_due_at";

    @Transactional(readOnly = true)
    public List<Map<String, Object>> tickets() {
        Me m = me();
        return Rows.api(jdbc.sql("SELECT " + TICKET_COLS + " FROM support.tickets t WHERE t.account_id = :a ORDER BY t.created_at DESC LIMIT 200").param("a", m.accountId()).query().listOfRows());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> ticket(UUID id) {
        Me m = me();
        Map<String, Object> t = jdbc.sql("SELECT " + TICKET_COLS + " FROM support.tickets t WHERE t.id = :id AND t.account_id = :a").param("id", id).param("a", m.accountId()).query().listOfRows()
            .stream().findFirst().orElseThrow(() -> ApiException.notFound("Ticket"));
        Map<String, Object> out = new LinkedHashMap<>(Rows.api(t));
        List<Map<String, Object>> comments = new ArrayList<>();
        for (Map<String, Object> c : jdbc.sql("SELECT body, from_customer, created_at FROM support.ticket_comments WHERE ticket_id = :t AND NOT internal ORDER BY created_at, id").param("t", id).query().listOfRows()) {
            Map<String, Object> x = new LinkedHashMap<>(Rows.api(c));
            x.put("author", Boolean.TRUE.equals(c.get("from_customer")) ? "You" : "Support");
            comments.add(x);
        }
        out.put("comments", comments);
        out.put("feedback", jdbc.sql("SELECT rating, comment FROM support.customer_feedback WHERE ticket_id = :t").param("t", id).query().listOfRows().stream().findFirst().map(Rows::api).orElse(null));
        return out;
    }

    @Transactional
    public Map<String, Object> createTicket(TicketIn in) {
        Me m = me();
        Map<String, Object> t = tickets.createFromPortal(m.accountId(), m.contactId(), m.name(), m.email(), in.subject(), in.description(), in.priority());
        return ticket((UUID) t.get("id"));
    }

    @Transactional
    public Map<String, Object> reply(UUID id, String body) {
        Me m = me();
        ticket(id);   // proves the ticket belongs to the caller's account
        tickets.portalReply(id, body);
        return ticket(id);
    }

    @Transactional
    public Map<String, Object> feedback(UUID id, Feedback in) {
        Me m = me();
        Map<String, Object> t = ticket(id);
        if (!List.of("RESOLVED", "CLOSED").contains(t.get("status"))) throw ApiException.conflict("TICKET_NOT_RESOLVED", "You can rate a ticket once it is resolved");
        if (in.rating() == null || in.rating() < 1 || in.rating() > 5) throw ApiException.invalid("rating", "must be between 1 and 5");
        try {
            jdbc.sql("INSERT INTO support.customer_feedback (tenant_id, ticket_id, rating, comment) VALUES (platform.current_tenant(), :t, :r, :c)")
                .param("t", id).param("r", in.rating()).param("c", in.comment() == null ? null : in.comment().trim()).update();
        } catch (DuplicateKeyException e) { throw ApiException.conflict("ALREADY_RATED", "You have already rated this ticket"); }
        audit.record("ticket.feedback", "ticket", id, Map.of("rating", in.rating(), "channel", "PORTAL"));
        return ticket(id);
    }

    // ---- quotations
    @Transactional(readOnly = true)
    public List<Map<String, Object>> quotations() {
        Me m = me();
        return Rows.api(jdbc.sql("""
            SELECT id, number, name, status, currency, valid_until, total, sent_at, closed_at FROM quotes.quotations
            WHERE account_id = :a AND status = ANY(CAST(:s AS text[])) ORDER BY created_at DESC LIMIT 200""").param("a", m.accountId()).param("s", QUOTE_VISIBLE.toArray(new String[0])).query().listOfRows());
    }

    private Map<String, Object> quoteRow(UUID id, Me m, boolean lock) {
        return jdbc.sql("SELECT * FROM quotes.quotations WHERE id = :id AND account_id = :a AND status = ANY(CAST(:s AS text[]))" + (lock ? " FOR UPDATE" : ""))
            .param("id", id).param("a", m.accountId()).param("s", QUOTE_VISIBLE.toArray(new String[0])).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Quotation"));
    }
    private List<Map<String, Object>> quoteLines(UUID id) {
        return jdbc.sql("SELECT * FROM quotes.quotation_lines WHERE quotation_id = :q ORDER BY position").param("q", id).query().listOfRows();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> quotation(UUID id) {
        Me m = me();
        Map<String, Object> q = quoteRow(id, m, false);
        Map<String, Object> out = new LinkedHashMap<>(Rows.api(Map.of("id", q.get("id"), "number", q.get("number"), "name", q.get("name"), "status", q.get("status"), "currency", q.get("currency"),
            "subtotal", q.get("subtotal"), "discount_total", q.get("discount_total"), "tax_total", q.get("tax_total"), "total", q.get("total"))));
        out.put("validUntil", q.get("valid_until") == null ? null : q.get("valid_until").toString());
        out.put("terms", q.get("terms"));
        out.put("lines", Rows.api(quoteLines(id).stream().map(l -> Map.of("description", l.get("description"), "quantity", l.get("quantity"), "unit_price", l.get("unit_price"),
            "discount_pct", l.get("discount_pct"), "tax_rate", l.get("tax_rate"), "line_total", l.get("line_total"))).<Map<String, Object>>map(x -> new LinkedHashMap<>(x)).toList()));
        return out;
    }

    @Transactional
    public Map<String, Object> decideQuotation(UUID id, boolean accept, SignIn in) {
        Me m = me();
        Map<String, Object> q = quoteRow(id, m, true);
        if (!"SENT".equals(q.get("status"))) throw ApiException.conflict("INVALID_STATE", "Only a quotation that was sent to you can be accepted or declined");
        if (accept) {
            requireConsent(in);
            if (q.get("valid_until") != null && java.time.LocalDate.parse(q.get("valid_until").toString().substring(0, 10)).isBefore(java.time.LocalDate.now()))
                throw ApiException.conflict("QUOTATION_EXPIRED", "This quotation is past its validity date. Ask your account manager for a new one.");
            signatures.record("quotation", id, in.signedBy(), m.email(), "CUSTOMER", null, SignatureService.cleanImage(in.signatureImage()),
                SignatureService.hash(SignatureService.quotationText(q, quoteLines(id))), null);
        } else if (in == null || in.signedBy() == null || in.signedBy().isBlank()) throw ApiException.invalid("reason", "tell us why you are declining");
        jdbc.sql("UPDATE quotes.quotations SET status = :st, closed_at = now(), decline_reason = :r, updated_at = now() WHERE id = :id")
            .param("st", accept ? "ACCEPTED" : "DECLINED").param("r", accept ? null : in.signedBy().trim()).param("id", id).update();
        String ev = accept ? "quotation.accepted" : "quotation.declined";
        audit.record(ev, "quotation", id, Map.of("number", q.get("number"), "channel", "PORTAL", "by", m.email()));
        outbox.publish(ev, "quotation", id, Map.of("id", id, "number", q.get("number"), "channel", "PORTAL"));
        notifyOwner((UUID) q.get("owner_id"), ev, (accept ? "Quotation accepted by " : "Quotation declined by ") + m.name(), String.valueOf(q.get("number")), "quotation", id);
        return quotation(id);
    }

    // ---- contracts
    @Transactional(readOnly = true)
    public List<Map<String, Object>> contracts() {
        Me m = me();
        return Rows.api(jdbc.sql("""
            SELECT id, number, title, status, start_date, end_date, value, currency, signed_at, signed_by, contract_version FROM sales.contracts
            WHERE account_id = :a AND status = ANY(CAST(:s AS text[])) ORDER BY created_at DESC LIMIT 200""").param("a", m.accountId()).param("s", CONTRACT_VISIBLE.toArray(new String[0])).query().listOfRows());
    }
    private Map<String, Object> contractRow(UUID id, Me m, boolean lock) {
        return jdbc.sql("SELECT * FROM sales.contracts WHERE id = :id AND account_id = :a AND status = ANY(CAST(:s AS text[]))" + (lock ? " FOR UPDATE" : ""))
            .param("id", id).param("a", m.accountId()).param("s", CONTRACT_VISIBLE.toArray(new String[0])).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Contract"));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> contract(UUID id) {
        Me m = me();
        Map<String, Object> c = contractRow(id, m, false);
        Map<String, Object> out = new LinkedHashMap<>(Rows.api(c));
        for (String hide : List.of("ownerId", "createdBy", "updatedBy", "documentId", "renewedFrom", "noticeSentAt", "opportunityId", "tenantId")) out.remove(hide);
        out.put("signatures", signatures.verify("contract", id, SignatureService.hash(SignatureService.contractText(c))));
        return out;
    }

    @Transactional
    public Map<String, Object> signContract(UUID id, SignIn in) {
        Me m = me();
        Map<String, Object> c = contractRow(id, m, true);
        if (!"APPROVED".equals(c.get("status"))) throw ApiException.conflict("INVALID_STATE", "This contract is not waiting for your signature");
        requireConsent(in);
        signatures.record("contract", id, in.signedBy(), m.email(), "CUSTOMER", null, SignatureService.cleanImage(in.signatureImage()), SignatureService.hash(SignatureService.contractText(c)), null);
        jdbc.sql("UPDATE sales.contracts SET status = 'SIGNED', signed_at = now(), signed_by = :by, signature_ref = 'PORTAL', updated_at = now(), version = version + 1 WHERE id = :id")
            .param("by", in.signedBy().trim()).param("id", id).update();
        audit.record("contract.sign", "contract", id, Map.of("number", c.get("number"), "channel", "PORTAL", "by", m.email()));
        outbox.publish("contract.signed", "contract", id, Map.of("id", id, "number", c.get("number"), "channel", "PORTAL"));
        notifyOwner((UUID) c.get("owner_id"), "contract.signed", "Contract signed by " + m.name(), String.valueOf(c.get("number")), "contract", id);
        return contract(id);
    }

    // ---- orders
    @Transactional(readOnly = true)
    public List<Map<String, Object>> orders() {
        Me m = me();
        return Rows.api(jdbc.sql("""
            SELECT id, number, status, order_date, delivery_date, delivery_status, total, currency FROM sales.sales_orders
            WHERE account_id = :a AND status <> 'DRAFT' ORDER BY created_at DESC LIMIT 200""").param("a", m.accountId()).query().listOfRows());
    }

    // ---- PDF
    @Transactional(readOnly = true)
    public byte[] quotationPdf(UUID id) {
        Me m = me();
        Map<String, Object> q = quotation(id);
        return pdf.quotation(q, accountName(m));
    }
    @Transactional(readOnly = true)
    public Object[] contractPdf(UUID id) {
        Me m = me();
        Map<String, Object> raw = contractRow(id, m, false);
        Map<String, Object> view = contract(id);
        String hash = SignatureService.hash(SignatureService.contractText(raw));
        List<Map<String, Object>> sigs = signatures.raw("contract", id);
        return new Object[] {pdf.contract(view, accountName(m), PdfService.sigs(sigs), sigs.stream().allMatch(s -> hash.equals(s.get("document_hash")))), raw.get("number")};
    }
    @Transactional(readOnly = true)
    public Object[] orderPdf(UUID id) {
        Me m = me();
        Map<String, Object> o = jdbc.sql("SELECT * FROM sales.sales_orders WHERE id = :id AND account_id = :a AND status <> 'DRAFT'").param("id", id).param("a", m.accountId()).query().listOfRows()
            .stream().findFirst().orElseThrow(() -> ApiException.notFound("Order"));
        return new Object[] {pdf.order(Rows.api(o), accountName(m)), o.get("number")};
    }

    private String accountName(Me m) { return jdbc.sql("SELECT name FROM sales.accounts WHERE id = :a").param("a", m.accountId()).query(String.class).single(); }
    private static void requireConsent(SignIn in) {
        if (in == null || in.signedBy() == null || in.signedBy().trim().length() < 2) throw ApiException.invalid("signedBy", "type your full name to sign");
        if (!Boolean.TRUE.equals(in.agree())) throw ApiException.invalid("agree", "confirm that you have read and agree to the document");
    }
    private void notifyOwner(UUID owner, String kind, String title, String body, String type, UUID id) {
        if (owner != null) chat.notify(owner, kind, title, body, type, id);
    }
}
