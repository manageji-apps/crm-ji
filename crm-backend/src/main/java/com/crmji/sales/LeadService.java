package com.crmji.sales;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Lead lifecycle: contact, qualify, disqualify, reopen, assign and duplicate-safe conversion (SRS 5.3, 13). */
@Service
public class LeadService {
    public record OpportunityPart(String name, BigDecimal amount, LocalDate expectedCloseDate, UUID pipelineId, UUID stageId, String currency) {}
    public record ConvertRequest(UUID accountId, UUID contactId, Boolean forceNewAccount, Boolean createOpportunity, OpportunityPart opportunity) {}

    private static final Map<String, Set<String>> ALLOWED = Map.of(
        "NEW", Set.of("CONTACTED", "QUALIFIED", "DISQUALIFIED"),
        "CONTACTED", Set.of("QUALIFIED", "DISQUALIFIED"),
        "QUALIFIED", Set.of("DISQUALIFIED"),
        "DISQUALIFIED", Set.of("NEW"),
        "CONVERTED", Set.of());

    private final JdbcClient jdbc;
    private final CrudService crud;
    private final EntityRegistry reg;
    private final AuditService audit;
    private final OutboxService outbox;
    private final LeadHook hook;

    public LeadService(JdbcClient jdbc, CrudService crud, EntityRegistry reg, AuditService audit, OutboxService outbox, LeadHook hook) {
        this.jdbc = jdbc; this.crud = crud; this.reg = reg; this.audit = audit; this.outbox = outbox; this.hook = hook;
    }

    private EntityDef def() { return reg.require("leads"); }

    @Transactional
    public Map<String, Object> contacted(UUID id) {
        CrmPrincipal.require().need("lead.write");
        Map<String, Object> lead = crud.load(def(), id, true);
        if ("CONTACTED".equals(lead.get("status"))) return crud.get(def(), id);
        return transition(lead, "CONTACTED", null, null);
    }

    @Transactional
    public Map<String, Object> qualify(UUID id, String rating, String note) {
        CrmPrincipal.require().need("lead.write");
        Map<String, Object> lead = crud.load(def(), id, true);
        if (lead.get("email") == null && lead.get("phone") == null)
            throw ApiException.invalid("email", "a lead needs an e-mail or a phone number before it can be qualified");
        if (rating != null && !Set.of("HOT", "WARM", "COLD").contains(rating)) throw ApiException.invalid("rating", "must be HOT, WARM or COLD");
        return transition(lead, "QUALIFIED", note, rating);
    }

    @Transactional
    public Map<String, Object> disqualify(UUID id, String reason) {
        CrmPrincipal.require().need("lead.write");
        if (reason == null || reason.isBlank()) throw ApiException.invalid("reason", "is required");
        Map<String, Object> lead = crud.load(def(), id, true);
        return transition(lead, "DISQUALIFIED", reason.trim(), null);
    }

    @Transactional
    public Map<String, Object> reopen(UUID id) {
        CrmPrincipal.require().need("lead.write");
        return transition(crud.load(def(), id, true), "NEW", "Reopened", null);
    }

    private Map<String, Object> transition(Map<String, Object> lead, String to, String reason, String rating) {
        CrmPrincipal p = CrmPrincipal.require();
        String from = (String) lead.get("status");
        if (!ALLOWED.getOrDefault(from, Set.of()).contains(to))
            throw ApiException.conflict("INVALID_STATE", "A lead cannot move from " + from + " to " + to);
        UUID id = (UUID) lead.get("id");
        jdbc.sql("""
            UPDATE sales.leads SET status = CAST(:s AS text), rating = COALESCE(CAST(:r AS text), rating),
              first_contact_at = CASE WHEN CAST(:s AS text) IN ('CONTACTED','QUALIFIED') THEN COALESCE(first_contact_at, now()) ELSE first_contact_at END,
              disqualify_reason = CASE WHEN CAST(:s AS text) = 'DISQUALIFIED' THEN CAST(:why AS text) ELSE NULL END,
              version = version + 1, updated_at = now(), updated_by = :u WHERE id = :id""")
            .param("s", to).param("r", rating).param("why", reason).param("u", p.userId()).param("id", id).update();
        jdbc.sql("INSERT INTO sales.lead_status_history (tenant_id, lead_id, from_status, to_status, reason, changed_by) VALUES (:t, :l, :f, :to, :why, :u)")
            .param("t", lead.get("tenant_id")).param("l", id).param("f", from).param("to", to).param("why", reason).param("u", p.userId()).update();
        audit.record("lead." + to.toLowerCase(), "lead", id, Map.of("status", from), Map.of("status", to));
        String event = switch (to) { case "QUALIFIED" -> "lead.qualified"; case "DISQUALIFIED" -> "lead.disqualified"; default -> "lead.updated"; };
        outbox.publish(event, "lead", id, Map.of("id", id, "status", to));
        return crud.get(def(), id);
    }

    @Transactional
    public Map<String, Object> assign(UUID id, UUID ownerId, String reason) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("lead.all");
        if (ownerId == null) throw ApiException.invalid("ownerId", "is required");
        Map<String, Object> lead = crud.load(def(), id, true);
        if ("CONVERTED".equals(lead.get("status"))) throw ApiException.conflict("LEAD_CONVERTED", "A converted lead cannot be reassigned");
        boolean eligible = jdbc.sql("""
            SELECT count(*) FROM identity.users u WHERE u.id = :o AND u.status = 'ACTIVE' AND EXISTS (
              SELECT 1 FROM identity.user_roles ur JOIN identity.role_permissions rp ON rp.role_id = ur.role_id
              WHERE ur.user_id = u.id AND rp.permission_code = 'lead.write')""").param("o", ownerId).query(Long.class).single() > 0;
        if (!eligible) throw ApiException.invalid("ownerId", "must be an active user who can work leads");
        recordAssignment(lead, ownerId, reason == null ? "Manual assignment" : reason, p.userId());
        return crud.get(def(), id);
    }

    /** Shared by manual assignment and the automatic assignment workflow. */
    public void recordAssignment(Map<String, Object> lead, UUID newOwner, String reason, UUID by) {
        UUID id = (UUID) lead.get("id");
        jdbc.sql("UPDATE sales.leads SET owner_id = :o, version = version + 1, updated_at = now() WHERE id = :id").param("o", newOwner).param("id", id).update();
        jdbc.sql("INSERT INTO sales.lead_assignments (tenant_id, lead_id, from_owner, to_owner, reason, assigned_by) VALUES (:t, :l, :f, :o, :r, :b)")
            .param("t", lead.get("tenant_id")).param("l", id).param("f", lead.get("owner_id")).param("o", newOwner).param("r", reason).param("b", by).update();
        jdbc.sql("UPDATE identity.users SET last_assigned_at = now() WHERE id = :o").param("o", newOwner).update();
        audit.record("lead.assigned", "lead", id, Map.of("ownerId", String.valueOf(lead.get("owner_id"))), Map.of("ownerId", newOwner.toString(), "reason", reason));
        outbox.publish("lead.assigned", "lead", id, Map.of("id", id, "ownerId", newOwner));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> history(UUID id) {
        crud.get(def(), id);   // visibility
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", Rows.api(jdbc.sql("""
            SELECT h.*, (SELECT full_name FROM identity.users u WHERE u.id = h.changed_by) AS changed_by_name
            FROM sales.lead_status_history h WHERE h.lead_id = :l ORDER BY h.changed_at""").param("l", id).query().listOfRows()));
        m.put("assignments", Rows.api(jdbc.sql("""
            SELECT a.*, (SELECT full_name FROM identity.users u WHERE u.id = a.to_owner) AS to_owner_name,
                   (SELECT full_name FROM identity.users u WHERE u.id = a.from_owner) AS from_owner_name
            FROM sales.lead_assignments a WHERE a.lead_id = :l ORDER BY a.assigned_at""").param("l", id).query().listOfRows()));
        return m;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> duplicates(UUID id) {
        Map<String, Object> lead = crud.get(def(), id);
        return Rows.api(jdbc.sql("""
            SELECT id, name, company, email, phone, status, created_at FROM sales.leads
            WHERE id <> :id AND ((CAST(:e AS text) IS NOT NULL AND lower(email) = lower(CAST(:e AS text)))
               OR (CAST(:d AS text) IS NOT NULL AND length(CAST(:d AS text)) >= 7 AND regexp_replace(coalesce(phone,''), '\\D', '', 'g') = CAST(:d AS text)))
            ORDER BY created_at LIMIT 20""")
            .param("id", id).param("e", lead.get("email")).param("d", lead.get("phone") == null ? null : ((String) lead.get("phone")).replaceAll("\\D", "")).query().listOfRows());
    }

    // ------------------------------------------------------------------ conversion
    @Transactional
    public Map<String, Object> convert(UUID id, ConvertRequest req) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("lead.write"); p.need("account.write"); p.need("contact.write");
        boolean makeOpp = req == null || req.createOpportunity() == null || req.createOpportunity();
        if (makeOpp) p.need("opportunity.write");
        Map<String, Object> lead = crud.load(def(), id, true);          // row lock: concurrent conversions serialise here
        if ("CONVERTED".equals(lead.get("status"))) throw ApiException.conflict("ALREADY_CONVERTED", "The lead has already been converted");
        if (!"QUALIFIED".equals(lead.get("status"))) throw ApiException.conflict("INVALID_STATE", "Only a qualified lead can be converted");

        UUID ownerForNew = lead.get("owner_id") != null && (lead.get("owner_id").equals(p.userId()) || p.has("account.all")) ? (UUID) lead.get("owner_id") : p.userId();
        String company = (String) lead.get("company"), leadName = (String) lead.get("name");

        // -- account: explicit, else an existing one with the same name, else a new one
        UUID accountId = req == null ? null : req.accountId();
        boolean accountCreated = false;
        if (accountId != null) exists("sales.accounts", accountId, "accountId");
        else if (company != null && !(req != null && Boolean.TRUE.equals(req.forceNewAccount())))
            accountId = jdbc.sql("SELECT id FROM sales.accounts WHERE lower(name) = lower(:n) ORDER BY created_at LIMIT 1").param("n", company).query(UUID.class).optional().orElse(null);
        if (accountId == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", company != null ? company : leadName);
            body.put("type", "PROSPECT");
            body.put("ownerId", ownerForNew);
            if (lead.get("phone") != null && company != null) body.put("phone", lead.get("phone"));
            accountId = UUID.fromString((String) idOf(crud.create(reg.require("accounts"), body)));
            accountCreated = true;
        }

        // -- contact: explicit, else matched on e-mail / phone, else new
        UUID contactId = req == null ? null : req.contactId();
        boolean contactCreated = false;
        if (contactId != null) exists("sales.contacts", contactId, "contactId");
        else contactId = findContact((String) lead.get("email"), (String) lead.get("phone"));
        if (contactId == null) {
            String[] parts = leadName.trim().split("\\s+");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("lastName", parts[parts.length - 1]);
            if (parts.length > 1) body.put("firstName", String.join(" ", java.util.Arrays.copyOf(parts, parts.length - 1)));
            body.put("email", lead.get("email")); body.put("phone", lead.get("phone")); body.put("jobTitle", lead.get("job_title"));
            body.put("accountId", accountId); body.put("ownerId", ownerForNew);
            body.put("consentEmail", lead.get("consent_marketing"));
            contactId = UUID.fromString((String) idOf(crud.create(reg.require("contacts"), body)));
            contactCreated = true;
        } else {
            jdbc.sql("INSERT INTO sales.account_contacts (account_id, contact_id, tenant_id, relationship) VALUES (:a, :c, :t, 'LEAD_CONVERSION') ON CONFLICT DO NOTHING")
                .param("a", accountId).param("c", contactId).param("t", lead.get("tenant_id")).update();
        }

        // -- opportunity
        UUID oppId = null;
        if (makeOpp) {
            OpportunityPart o = req == null ? null : req.opportunity();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", o != null && o.name() != null ? o.name() : (company != null ? company : leadName) + " - opportunity");
            body.put("accountId", accountId); body.put("primaryContactId", contactId); body.put("ownerId", ownerForNew);
            BigDecimal amount = o != null && o.amount() != null ? o.amount() : (BigDecimal) lead.get("estimated_value");
            if (amount != null) body.put("amount", amount);
            if (o != null && o.expectedCloseDate() != null) body.put("expectedCloseDate", o.expectedCloseDate().toString());
            if (o != null && o.pipelineId() != null) body.put("pipelineId", o.pipelineId());
            if (o != null && o.stageId() != null) body.put("stageId", o.stageId());
            String currency = o != null && o.currency() != null ? o.currency() : (String) lead.get("currency");
            if (currency != null) body.put("currency", currency);
            if (lead.get("source_id") != null) body.put("sourceId", lead.get("source_id"));
            if (lead.get("requirements") != null) body.put("description", lead.get("requirements"));
            oppId = UUID.fromString((String) idOf(crud.create(reg.require("opportunities"), body)));
            jdbc.sql("UPDATE sales.opportunities SET lead_id = :l WHERE id = :o").param("l", id).param("o", oppId).update();
        }

        // -- finalise the lead
        jdbc.sql("""
            UPDATE sales.leads SET status = 'CONVERTED', converted_account_id = :a, converted_contact_id = :c, converted_opportunity_id = :o,
              version = version + 1, updated_at = now(), updated_by = :u WHERE id = :id""")
            .param("a", accountId).param("c", contactId).param("o", oppId).param("u", p.userId()).param("id", id).update();
        jdbc.sql("""
            INSERT INTO sales.lead_conversions (tenant_id, lead_id, account_id, contact_id, opportunity_id, account_created, contact_created, converted_by)
            VALUES (:t, :l, :a, :c, :o, :ac, :cc, :u)""")
            .param("t", lead.get("tenant_id")).param("l", id).param("a", accountId).param("c", contactId).param("o", oppId)
            .param("ac", accountCreated).param("cc", contactCreated).param("u", p.userId()).update();
        jdbc.sql("INSERT INTO sales.lead_status_history (tenant_id, lead_id, from_status, to_status, reason, changed_by) VALUES (:t, :l, 'QUALIFIED', 'CONVERTED', 'Lead converted', :u)")
            .param("t", lead.get("tenant_id")).param("l", id).param("u", p.userId()).update();
        // the lead's open and past activities now also belong to the new records
        jdbc.sql("""
            UPDATE sales.activities SET account_id = COALESCE(account_id, :a), contact_id = COALESCE(contact_id, :c), opportunity_id = COALESCE(opportunity_id, :o)
            WHERE lead_id = :l""").param("a", accountId).param("c", contactId).param("o", oppId).param("l", id).update();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("leadId", id); result.put("accountId", accountId); result.put("contactId", contactId); result.put("opportunityId", oppId);
        result.put("accountCreated", accountCreated); result.put("contactCreated", contactCreated); result.put("opportunityCreated", oppId != null);
        audit.record("lead.converted", "lead", id, Map.of("status", "QUALIFIED"), result);
        outbox.publish("lead.converted", "lead", id, result);
        return result;
    }

    private UUID findContact(String email, String phone) {
        String digits = phone == null ? null : phone.replaceAll("\\D", "");
        if (email == null && (digits == null || digits.length() < 7)) return null;
        return jdbc.sql("""
            SELECT id FROM sales.contacts
            WHERE (CAST(:e AS text) IS NOT NULL AND lower(email) = lower(CAST(:e AS text)))
               OR (CAST(:d AS text) IS NOT NULL AND length(CAST(:d AS text)) >= 7
                   AND (regexp_replace(coalesce(phone,''), '\\D', '', 'g') = CAST(:d AS text) OR regexp_replace(coalesce(mobile,''), '\\D', '', 'g') = CAST(:d AS text)))
            ORDER BY created_at LIMIT 1""").param("e", email).param("d", digits).query(UUID.class).optional().orElse(null);
    }
    private void exists(String table, UUID id, String field) {
        if (jdbc.sql("SELECT count(*) FROM " + table + " WHERE id = :id").param("id", id).query(Long.class).single() == 0)
            throw ApiException.invalid(field, "does not exist");
    }
    private static Object idOf(Map<String, Object> m) { return m.get("id").toString(); }
}
