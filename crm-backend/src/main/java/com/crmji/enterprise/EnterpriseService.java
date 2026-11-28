package com.crmji.enterprise;

import com.crmji.audit.AuditService;
import com.crmji.integration.OutboxService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.CrudService;
import com.crmji.shared.EntityDef;
import com.crmji.shared.EntityRegistry;
import com.crmji.shared.Rows;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Workflow steps of the enterprise modules: sales orders, contracts, subscriptions, partner deal registration and field visits.
 * Every step loads the record through the generic CRUD service (so tenant, permission and ownership checks apply), locks the row, checks the
 * state machine, writes the change, an audit entry and an outbox event in one transaction.
 */
@Service
public class EnterpriseService {
    private final JdbcClient jdbc;
    private final CrudService crud;
    private final EntityRegistry reg;
    private final AuditService audit;
    private final OutboxService outbox;

    private final com.crmji.documents.SignatureService signatures;

    public EnterpriseService(JdbcClient jdbc, CrudService crud, EntityRegistry reg, AuditService audit, OutboxService outbox, com.crmji.documents.SignatureService signatures) {
        this.jdbc = jdbc; this.crud = crud; this.reg = reg; this.audit = audit; this.outbox = outbox; this.signatures = signatures;
    }

    /** A record the caller may read (permission and owner scope applied), in API form. */
    @Transactional(readOnly = true)
    public Map<String, Object> read(String resource, UUID id) { return crud.get(def(resource), id); }
    /** The stored (snake_case) contract row, used for hashing what is signed. */
    @Transactional(readOnly = true)
    public Map<String, Object> contractRow(UUID id) { CrmPrincipal.require().need("contract.read"); return crud.load(def("contracts"), id, false); }

    private EntityDef def(String r) { return reg.require(r); }

    /** Change the row and bump version / audit columns. `sets` is static SQL written in this class, never user input. */
    private void change(String table, UUID id, String sets, Map<String, Object> prm) {
        jdbc.sql("UPDATE " + table + " SET " + sets + ", updated_at = now(), updated_by = :__me, version = version + 1 WHERE id = :__id")
            .params(prm).param("__me", CrmPrincipal.require().userId()).param("__id", id).update();
    }
    private Map<String, Object> m(Object... kv) { Map<String, Object> r = new LinkedHashMap<>(); for (int i = 0; i < kv.length; i += 2) r.put((String) kv[i], kv[i + 1]); return r; }
    private void state(Map<String, Object> row, String what, Set<String> allowed) {
        if (!allowed.contains((String) row.get("status")))
            throw ApiException.conflict("INVALID_STATE", what + " is " + row.get("status") + "; this step needs " + String.join(" or ", allowed));
    }

    // ================================================================== sales orders
    @Transactional
    public Map<String, Object> orderFromQuotation(UUID quotationId) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("order.write");
        List<Map<String, Object>> q = jdbc.sql("SELECT id, status, account_id, opportunity_id, currency, total, owner_id FROM quotes.quotations WHERE id = :id FOR UPDATE")
            .param("id", quotationId).query().listOfRows();
        if (q.isEmpty()) throw ApiException.notFound("Quotation");
        Map<String, Object> qt = q.get(0);
        if (!p.has("quote.all") && !p.userId().equals(qt.get("owner_id"))) throw ApiException.notFound("Quotation");
        if (!"ACCEPTED".equals(qt.get("status"))) throw ApiException.conflict("INVALID_STATE", "Only an accepted quotation can become a sales order");
        boolean exists = jdbc.sql("SELECT count(*) FROM sales.sales_orders WHERE quotation_id = :q AND status <> 'CANCELLED'").param("q", quotationId).query(Long.class).single() > 0;
        if (exists) throw ApiException.conflict("ORDER_EXISTS", "This quotation already has a sales order");
        Map<String, Object> body = m("accountId", qt.get("account_id"), "opportunityId", qt.get("opportunity_id"), "quotationId", quotationId, "currency", qt.get("currency"),
            "total", qt.get("total"));
        return crud.create(def("sales-orders"), body);
    }

    @Transactional
    public Map<String, Object> confirmOrder(UUID id) {
        Map<String, Object> o = loadForStep("sales-orders", id, "order.write");
        state(o, "Order", Set.of("DRAFT"));
        if (((BigDecimal) o.get("total")).signum() <= 0) throw ApiException.invalid("total", "must be greater than zero to confirm an order");
        change("sales.sales_orders", id, "status = 'CONFIRMED', confirmed_at = now()", Map.of());
        audit.record("order.confirmed", "sales_order", id, Map.of("number", o.get("number"), "total", o.get("total")));
        outbox.publish("order.confirmed", "sales_order", id, Map.of("id", id, "number", o.get("number"), "accountId", o.get("account_id")));
        return crud.get(def("sales-orders"), id);
    }

    @Transactional
    public Map<String, Object> cancelOrder(UUID id, String reason) {
        Map<String, Object> o = loadForStep("sales-orders", id, "order.write");
        state(o, "Order", Set.of("DRAFT", "CONFIRMED"));
        if (reason == null || reason.isBlank()) throw ApiException.invalid("reason", "is required to cancel an order");
        change("sales.sales_orders", id, "status = 'CANCELLED', cancelled_at = now(), cancel_reason = :r", m("r", reason.trim()));
        audit.record("order.cancelled", "sales_order", id, Map.of("number", o.get("number"), "reason", reason.trim()));
        outbox.publish("order.cancelled", "sales_order", id, Map.of("id", id, "number", o.get("number")));
        return crud.get(def("sales-orders"), id);
    }

    @Transactional
    public Map<String, Object> fulfilOrder(UUID id, String deliveryStatus) {
        Map<String, Object> o = loadForStep("sales-orders", id, "order.write");
        state(o, "Order", Set.of("CONFIRMED"));
        change("sales.sales_orders", id, "status = 'FULFILLED', delivery_status = :d", m("d", deliveryStatus == null || deliveryStatus.isBlank() ? "DELIVERED" : deliveryStatus.trim()));
        audit.record("order.fulfilled", "sales_order", id, Map.of("number", o.get("number")));
        outbox.publish("order.fulfilled", "sales_order", id, Map.of("id", id, "number", o.get("number")));
        return crud.get(def("sales-orders"), id);
    }

    // ================================================================== contracts
    @Transactional
    public Map<String, Object> contractStep(UUID id, String step, Map<String, Object> in) {
        CrmPrincipal p = CrmPrincipal.require();
        Map<String, Object> c = loadForStep("contracts", id, "contract.write");
        String number = (String) c.get("number");
        switch (step) {
            case "submit" -> {
                state(c, "Contract", Set.of("DRAFT"));
                if (c.get("terms") == null || ((String) c.get("terms")).isBlank()) throw ApiException.invalid("terms", "are required before a contract is submitted for review");
                change("sales.contracts", id, "status = 'IN_REVIEW'", Map.of());
            }
            case "approve" -> {
                state(c, "Contract", Set.of("IN_REVIEW"));
                if (!p.has("contract.all")) throw ApiException.forbidden("Approving a contract needs the contract.all permission");
                if (p.userId().equals(c.get("owner_id")) && !p.has("tenant.admin")) throw ApiException.forbidden("A contract cannot be approved by its own owner");
                change("sales.contracts", id, "status = 'APPROVED'", Map.of());
            }
            case "reject" -> {
                state(c, "Contract", Set.of("IN_REVIEW"));
                if (!p.has("contract.all")) throw ApiException.forbidden("Rejecting a contract needs the contract.all permission");
                change("sales.contracts", id, "status = 'DRAFT'", Map.of());
            }
            case "sign" -> {
                state(c, "Contract", Set.of("APPROVED"));
                String by = str(in, "signedBy");
                if (by == null) throw ApiException.invalid("signedBy", "is required");
                String image = com.crmji.documents.SignatureService.cleanImage(in.get("signatureImage"));
                signatures.record("contract", id, by, str(in, "signerEmail"), "STAFF", p.userId(), image, com.crmji.documents.SignatureService.hash(com.crmji.documents.SignatureService.contractText(c)), str(in, "intent"));
                change("sales.contracts", id, "status = 'SIGNED', signed_at = now(), signed_by = :by, signature_ref = :ref", m("by", by, "ref", str(in, "signatureRef")));
            }
            case "activate" -> {
                state(c, "Contract", Set.of("SIGNED"));
                if (c.get("start_date") == null || c.get("end_date") == null) throw ApiException.invalid("startDate", "and endDate are required to activate a contract");
                change("sales.contracts", id, "status = 'ACTIVE'", Map.of());
            }
            case "terminate" -> {
                state(c, "Contract", Set.of("SIGNED", "ACTIVE"));
                String reason = str(in, "reason");
                if (reason == null) throw ApiException.invalid("reason", "is required");
                change("sales.contracts", id, "status = 'TERMINATED'", Map.of());
                audit.record("contract.termination_reason", "contract", id, Map.of("number", number, "reason", reason));
            }
            default -> throw ApiException.bad("Unknown step " + step);
        }
        audit.record("contract." + step, "contract", id, Map.of("number", number));
        outbox.publish("contract." + (step.equals("sign") ? "signed" : step.equals("approve") ? "approved" : step + "d"), "contract", id, Map.of("id", id, "number", number));
        return crud.get(def("contracts"), id);
    }

    /** Renewal creates the next version as a new DRAFT contract starting the day after the old term and lasting as long; the old one is marked RENEWED. */
    @Transactional
    public Map<String, Object> renewContract(UUID id) {
        Map<String, Object> c = loadForStep("contracts", id, "contract.write");
        state(c, "Contract", Set.of("SIGNED", "ACTIVE", "EXPIRED"));
        LocalDate start = (LocalDate) toDate(c.get("start_date")), end = (LocalDate) toDate(c.get("end_date"));
        if (start == null || end == null) throw ApiException.invalid("endDate", "the contract needs a start and end date to be renewed");
        boolean already = jdbc.sql("SELECT count(*) FROM sales.contracts WHERE renewed_from = :id").param("id", id).query(Long.class).single() > 0;
        if (already) throw ApiException.conflict("ALREADY_RENEWED", "This contract was already renewed");
        long days = java.time.temporal.ChronoUnit.DAYS.between(start, end);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", c.get("title")); body.put("accountId", c.get("account_id")); body.put("opportunityId", c.get("opportunity_id")); body.put("ownerId", c.get("owner_id"));
        body.put("startDate", end.plusDays(1).toString()); body.put("endDate", end.plusDays(1).plusDays(days).toString()); body.put("value", c.get("value"));
        body.put("currency", c.get("currency")); body.put("autoRenew", c.get("auto_renew")); body.put("renewalNoticeDays", c.get("renewal_notice_days")); body.put("terms", c.get("terms"));
        Map<String, Object> next = crud.create(def("contracts"), body);
        UUID nextId = UUID.fromString(String.valueOf(next.get("id")));
        change("sales.contracts", nextId, "renewed_from = :f, contract_version = :v", m("f", id, "v", ((Number) c.get("contract_version")).intValue() + 1));
        change("sales.contracts", id, "status = 'RENEWED'", Map.of());
        audit.record("contract.renewed", "contract", id, Map.of("number", c.get("number"), "renewal", next.get("number")));
        outbox.publish("contract.renewed", "contract", id, Map.of("id", id, "renewalId", nextId));
        return crud.get(def("contracts"), nextId);
    }

    // ================================================================== subscriptions
    @Transactional
    public Map<String, Object> cancelSubscription(UUID id, String reason) {
        Map<String, Object> s = loadForStep("subscriptions", id, "subscription.write");
        state(s, "Subscription", Set.of("TRIAL", "ACTIVE", "PAST_DUE"));
        if (reason == null || reason.isBlank()) throw ApiException.invalid("reason", "is required to cancel a subscription");
        change("sales.subscriptions", id, "status = 'CANCELLED', cancelled_at = now(), cancel_reason = :r, auto_renew = false", m("r", reason.trim()));
        audit.record("subscription.cancelled", "subscription", id, Map.of("plan", s.get("plan"), "reason", reason.trim()));
        outbox.publish("subscription.cancelled", "subscription", id, Map.of("id", id, "accountId", s.get("account_id")));
        return crud.get(def("subscriptions"), id);
    }

    /** MRR / ARR, churn and expansion per currency (amounts are never converted between currencies). */
    @Transactional(readOnly = true)
    public Map<String, Object> subscriptionMetrics() {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("subscription.read");
        String scope = p.has("subscription.all") ? "" : " AND owner_id = :me";
        String mrr = "(CASE billing_period WHEN 'MONTHLY' THEN amount WHEN 'QUARTERLY' THEN amount / 3 ELSE amount / 12 END)";
        List<Map<String, Object>> rows = jdbc.sql("""
            SELECT currency,
              COALESCE(sum(%1$s) FILTER (WHERE status IN ('ACTIVE','PAST_DUE')), 0) AS mrr,
              count(*) FILTER (WHERE status IN ('ACTIVE','PAST_DUE')) AS active,
              count(*) FILTER (WHERE status = 'TRIAL') AS trials,
              count(*) FILTER (WHERE status = 'CANCELLED' AND cancelled_at >= now() - interval '30 days') AS churned_30d,
              COALESCE(sum(%1$s) FILTER (WHERE status = 'CANCELLED' AND cancelled_at >= now() - interval '30 days'), 0) AS churned_mrr_30d,
              count(*) FILTER (WHERE start_date >= current_date - 30 AND status <> 'CANCELLED') AS new_30d,
              COALESCE(sum(amount - previous_amount) FILTER (WHERE previous_amount IS NOT NULL AND amount > previous_amount AND status IN ('ACTIVE','PAST_DUE')), 0) AS expansion,
              COALESCE(sum(previous_amount - amount) FILTER (WHERE previous_amount IS NOT NULL AND amount < previous_amount AND status IN ('ACTIVE','PAST_DUE')), 0) AS contraction,
              count(*) FILTER (WHERE status IN ('ACTIVE','TRIAL') AND renewal_date BETWEEN current_date AND current_date + 90) AS renewals_90d
            FROM sales.subscriptions WHERE 1=1 %2$s GROUP BY currency ORDER BY currency""".formatted(mrr, scope)).param("me", p.userId()).query().listOfRows();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> x = new LinkedHashMap<>(Rows.api(r));
            BigDecimal mr = (BigDecimal) r.get("mrr");
            x.put("mrr", mr.setScale(2, java.math.RoundingMode.HALF_UP)); x.put("arr", mr.multiply(BigDecimal.valueOf(12)).setScale(2, java.math.RoundingMode.HALF_UP));
            long active = ((Number) r.get("active")).longValue(), churned = ((Number) r.get("churned_30d")).longValue();
            x.put("churnRate30d", active + churned == 0 ? 0 : Math.round(10000.0 * churned / (active + churned)) / 100.0);
            out.add(x);
        }
        return Map.of("currencies", out);
    }

    // ================================================================== partners and deal registration
    @Transactional
    public Map<String, Object> partnerStatus(UUID id, String to) {
        Map<String, Object> pr = loadForStep("partners", id, "partner.write");
        if (!Set.of("ONBOARDING", "VERIFIED", "ACTIVE", "SUSPENDED", "TERMINATED").contains(to)) throw ApiException.bad("Unknown partner status " + to);
        if (to.equals("ACTIVE") && pr.get("verified_at") == null && !"VERIFIED".equals(pr.get("status")) && !"SUSPENDED".equals(pr.get("status")))
            throw ApiException.conflict("NOT_VERIFIED", "A partner must be verified before it becomes active");
        change("sales.partners", id, to.equals("VERIFIED") ? "status = :s, verified_at = now()" : "status = :s", m("s", to));
        audit.record("partner.status", "partner", id, Map.of("from", pr.get("status"), "to", to));
        return crud.get(def("partners"), id);
    }

    @Transactional
    public Map<String, Object> decideDeal(UUID id, boolean approve, Integer protectDays, String reason) {
        Map<String, Object> d = loadForStep("deal-registrations", id, "partner.write");
        state(d, "Deal registration", Set.of("PENDING"));
        if (approve) {
            long other = jdbc.sql("SELECT count(*) FROM sales.deal_registrations WHERE opportunity_id = :o AND status = 'APPROVED' AND (protected_until IS NULL OR protected_until >= current_date)")
                .param("o", d.get("opportunity_id")).query(Long.class).single();
            if (other > 0) throw ApiException.conflict("CHANNEL_CONFLICT", "Another partner already holds an active registration for this opportunity");
            int days = protectDays == null ? 90 : protectDays;
            if (days < 1 || days > 730) throw ApiException.invalid("protectDays", "must be between 1 and 730");
            jdbc.sql("UPDATE sales.deal_registrations SET status = 'APPROVED', protected_until = current_date + :d, updated_at = now(), updated_by = :me, version = version + 1 WHERE id = :id")
                .param("d", days).param("me", CrmPrincipal.require().userId()).param("id", id).update();
        } else {
            if (reason == null || reason.isBlank()) throw ApiException.invalid("reason", "is required to reject a registration");
            change("sales.deal_registrations", id, "status = 'REJECTED', decision_reason = :r", m("r", reason.trim()));
        }
        audit.record(approve ? "deal_registration.approved" : "deal_registration.rejected", "deal_registration", id, Map.of("opportunityId", d.get("opportunity_id")));
        outbox.publish(approve ? "deal_registration.approved" : "deal_registration.rejected", "deal_registration", id, Map.of("id", id));
        return crud.get(def("deal-registrations"), id);
    }

    // ================================================================== field visits (location is only taken at an explicit check-in / check-out)
    @Transactional
    public Map<String, Object> visitCheckIn(UUID id, Map<String, Object> in) {
        Map<String, Object> v = loadForStep("visits", id, "visit.write");
        state(v, "Visit", Set.of("PLANNED"));
        BigDecimal lat = coordinate(in, "lat", 90), lng = coordinate(in, "lng", 180);
        change("sales.visits", id, "status = 'CHECKED_IN', check_in_at = now(), check_in_lat = :la, check_in_lng = :lo", m("la", lat, "lo", lng));
        audit.record("visit.checked_in", "visit", id, Map.of("accountId", v.get("account_id")));
        return crud.get(def("visits"), id);
    }

    @Transactional
    public Map<String, Object> visitCheckOut(UUID id, Map<String, Object> in) {
        Map<String, Object> v = loadForStep("visits", id, "visit.write");
        state(v, "Visit", Set.of("CHECKED_IN"));
        BigDecimal lat = in.get("lat") == null ? null : coordinate(in, "lat", 90), lng = in.get("lng") == null ? null : coordinate(in, "lng", 180);
        String notes = str(in, "notes"), outcome = str(in, "outcome");
        change("sales.visits", id, "status = 'COMPLETED', check_out_at = now(), check_out_lat = :la, check_out_lng = :lo, notes = COALESCE(:n, notes), outcome = COALESCE(:o, outcome)",
            m("la", lat, "lo", lng, "n", notes, "o", outcome));
        audit.record("visit.completed", "visit", id, Map.of("accountId", v.get("account_id")));
        outbox.publish("visit.completed", "visit", id, Map.of("id", id, "accountId", v.get("account_id")));
        return crud.get(def("visits"), id);
    }

    @Transactional
    public Map<String, Object> visitVerify(UUID id) {
        CrmPrincipal.require().need("visit.all");
        Map<String, Object> v = loadForStep("visits", id, "visit.all");
        state(v, "Visit", Set.of("COMPLETED"));
        if (CrmPrincipal.require().userId().equals(v.get("owner_id"))) throw ApiException.forbidden("A visit cannot be verified by the person who made it");
        change("sales.visits", id, "verified = true, verified_by = :me2", m("me2", CrmPrincipal.require().userId()));
        audit.record("visit.verified", "visit", id, Map.of());
        return crud.get(def("visits"), id);
    }

    // ================================================================== helpers
    private Map<String, Object> loadForStep(String resource, UUID id, String permission) {
        CrmPrincipal.require().need(permission);
        return crud.load(def(resource), id, true);
    }
    private static String str(Map<String, Object> in, String k) {
        Object v = in == null ? null : in.get(k);
        return v == null || v.toString().isBlank() ? null : v.toString().trim();
    }
    private static BigDecimal coordinate(Map<String, Object> in, String key, int max) {
        Object v = in == null ? null : in.get(key);
        if (v == null) throw ApiException.invalid(key, "is required");
        try {
            BigDecimal d = new BigDecimal(v.toString());
            if (d.abs().compareTo(BigDecimal.valueOf(max)) > 0) throw ApiException.invalid(key, "must be between -" + max + " and " + max);
            return d;
        } catch (NumberFormatException e) { throw ApiException.invalid(key, "must be a number"); }
    }
    static Object toDate(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDate) return v;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        return LocalDate.parse(v.toString().substring(0, 10));
    }
}
