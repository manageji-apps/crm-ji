package com.crmji.marketing;

import com.crmji.audit.AuditService;
import com.crmji.integration.OutboxService;
import com.crmji.sales.LeadHook;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import com.crmji.shared.TenantContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Campaigns in practice (SRS 5.9, 12): members, segment targeting, consent-aware sending, responses, web-form lead capture with
 * attribution, unsubscribe, and campaign performance. Rules enforced here, not in the screens:
 * <ul>
 * <li>consent is checked at send time against the live record, so a withdrawn consent or an opt-out always wins, and every skipped
 *     recipient is logged with the reason;</li>
 * <li>sending needs {@code campaign.send}, an ACTIVE e-mail campaign, a template that contains the unsubscribe link, and is idempotent
 *     (a recipient is never sent the same campaign twice);</li>
 * <li>a web form accepts a visitor only with explicit consent, drops honeypot hits silently and is rate limited per form and address.</li>
 * </ul>
 */
@Service
public class MarketingService {
    public record MembersIn(List<UUID> leadIds, List<UUID> contactIds) {}
    public record FormIn(String name, String email, String phone, String company, String message, Boolean consent, String website) {}

    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final int MAX_MEMBERS_PER_CALL = 1000;
    private static final com.fasterxml.jackson.databind.ObjectMapper OM = new com.fasterxml.jackson.databind.ObjectMapper();

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final OutboxService outbox;
    private final MailProvider mail;
    private final LeadHook leadHook;
    private final TransactionTemplate tx;
    private final FormRateLimiter limiter;
    private final String baseUrl;

    public MarketingService(JdbcClient jdbc, AuditService audit, OutboxService outbox, MailProvider mail, LeadHook leadHook,
                            PlatformTransactionManager tm, FormRateLimiter limiter, @Value("${crm.public-base-url:http://localhost:8095}") String baseUrl) {
        this.jdbc = jdbc; this.audit = audit; this.outbox = outbox; this.mail = mail; this.leadHook = leadHook;
        this.tx = new TransactionTemplate(tm); this.limiter = limiter; this.baseUrl = baseUrl.replaceAll("/+$", "");
    }

    // ------------------------------------------------------------------ members
    @Transactional(readOnly = true)
    public Map<String, Object> members(UUID campaignId, Map<String, String> q) {
        CrmPrincipal.require().need("campaign.read");
        campaign(campaignId, false);
        int page = Math.max(0, intOf(q.get("page"), 0)), size = Math.min(200, Math.max(1, intOf(q.get("size"), 50)));
        String status = q.get("status");
        Map<String, Object> prm = new HashMap<>();
        prm.put("c", campaignId); prm.put("st", status == null || status.isBlank() ? null : status);
        long total = jdbc.sql("SELECT count(*) FROM marketing.campaign_members WHERE campaign_id = :c AND (CAST(:st AS text) IS NULL OR status = CAST(:st AS text))").params(prm).query(Long.class).single();
        prm.put("lim", size); prm.put("off", page * size);
        List<Map<String, Object>> rows = jdbc.sql("""
            SELECT m.id, m.status, m.origin, m.excluded_reason, m.sent_at, m.responded_at, m.lead_id, m.contact_id,
                   coalesce(l.name, trim(coalesce(c.first_name, '') || ' ' || c.last_name)) AS name,
                   coalesce(l.email, c.email) AS email,
                   CASE WHEN m.lead_id IS NOT NULL THEN l.consent_marketing ELSE (c.consent_email AND NOT c.opt_out) END AS consent
            FROM marketing.campaign_members m
            LEFT JOIN sales.leads l ON l.id = m.lead_id LEFT JOIN sales.contacts c ON c.id = m.contact_id
            WHERE m.campaign_id = :c AND (CAST(:st AS text) IS NULL OR m.status = CAST(:st AS text))
            ORDER BY m.created_at, m.id LIMIT :lim OFFSET :off""").params(prm).query().listOfRows();
        return Rows.pageOf(Rows.api(rows), page, size, total);
    }

    @Transactional
    public Map<String, Object> addMembers(UUID campaignId, MembersIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("campaign.write");
        Map<String, Object> c = campaign(campaignId, true);
        requireOpen(c);
        List<UUID> leads = in == null || in.leadIds() == null ? List.of() : in.leadIds(), contacts = in == null || in.contactIds() == null ? List.of() : in.contactIds();
        if (leads.isEmpty() && contacts.isEmpty()) throw ApiException.invalid("leadIds", "Choose at least one lead or contact");
        if (leads.size() + contacts.size() > MAX_MEMBERS_PER_CALL) throw ApiException.invalid("leadIds", "At most " + MAX_MEMBERS_PER_CALL + " members per request");
        int added = 0, skipped = 0;
        for (UUID l : leads) { if (insertMember(campaignId, l, null, "MANUAL", p.userId())) added++; else skipped++; }
        for (UUID k : contacts) { if (insertMember(campaignId, null, k, "MANUAL", p.userId())) added++; else skipped++; }
        audit.record("campaign.members.added", "campaign", campaignId, Map.of("added", added, "skipped", skipped));
        return Map.of("added", added, "skipped", skipped);
    }

    @Transactional
    public void removeMember(UUID campaignId, UUID memberId) {
        CrmPrincipal.require().need("campaign.write");
        requireOpen(campaign(campaignId, true));
        Map<String, Object> m = jdbc.sql("SELECT status FROM marketing.campaign_members WHERE id = :m AND campaign_id = :c FOR UPDATE").param("m", memberId).param("c", campaignId).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.notFound("Member"));
        if ("SENT".equals(m.get("status")) || "RESPONDED".equals(m.get("status"))) throw ApiException.conflict("MEMBER_CONTACTED", "A recipient who was already contacted stays on the record");
        jdbc.sql("DELETE FROM marketing.campaign_members WHERE id = :m").param("m", memberId).update();
        audit.record("campaign.member.removed", "campaign", campaignId, Map.of("memberId", memberId.toString()));
    }

    /** @return false when the person is already a member (or does not exist in this tenant) */
    private boolean insertMember(UUID campaignId, UUID lead, UUID contact, String origin, UUID by) {
        boolean exists = lead != null
            ? jdbc.sql("SELECT count(*) FROM sales.leads WHERE id = :i").param("i", lead).query(Long.class).single() > 0
            : jdbc.sql("SELECT count(*) FROM sales.contacts WHERE id = :i").param("i", contact).query(Long.class).single() > 0;
        if (!exists) return false;
        return jdbc.sql("""
            INSERT INTO marketing.campaign_members (tenant_id, campaign_id, lead_id, contact_id, origin, created_by)
            VALUES (platform.current_tenant(), :c, :l, :k, :o, :u) ON CONFLICT DO NOTHING""")
            .param("c", campaignId).param("l", lead).param("k", contact).param("o", origin).param("u", by).update() > 0;
    }

    // ------------------------------------------------------------------ segments
    /** Resolves a segment to its people. Always returns each person's live consent so the caller can show it. */
    private List<Map<String, Object>> resolve(Map<String, Object> segment) {
        @SuppressWarnings("unchecked") Map<String, Object> cr = segment.get("criteria") instanceof org.postgresql.util.PGobject g ? OM.convertValue(Rows.tree(g.getValue()), Map.class) : Map.of();
        Map<String, Object> prm = new HashMap<>();
        StringBuilder w = new StringBuilder();
        boolean lead = "LEAD".equals(segment.get("entity"));
        String t = lead ? "l" : "c";
        if (cr.get("ownerId") != null) { w.append(" AND ").append(t).append(".owner_id = :owner"); prm.put("owner", UUID.fromString(cr.get("ownerId").toString())); }
        if (cr.get("tag") != null) { w.append(" AND :tag = ANY(").append(t).append(".tags)"); prm.put("tag", cr.get("tag").toString()); }
        if (lead) {
            if (cr.get("status") != null) { w.append(" AND l.status = :status"); prm.put("status", cr.get("status").toString()); }
            else w.append(" AND l.status NOT IN ('CONVERTED','DISQUALIFIED')");
            if (cr.get("rating") != null) { w.append(" AND l.rating = :rating"); prm.put("rating", cr.get("rating").toString()); }
            if (cr.get("minScore") instanceof Number n) { w.append(" AND l.score >= :minScore"); prm.put("minScore", n.intValue()); }
            if (cr.get("sourceId") != null) { w.append(" AND l.source_id = :src"); prm.put("src", UUID.fromString(cr.get("sourceId").toString())); }
            return jdbc.sql("SELECT l.id, l.name, l.email, l.company, l.consent_marketing AS consent FROM sales.leads l WHERE true" + w + " ORDER BY l.created_at, l.id LIMIT 5000").params(prm).query().listOfRows();
        }
        if (cr.get("city") != null) { w.append(" AND lower(c.city) = lower(:city)"); prm.put("city", cr.get("city").toString()); }
        return jdbc.sql("""
            SELECT c.id, trim(coalesce(c.first_name, '') || ' ' || c.last_name) AS name, c.email, a.name AS company, (c.consent_email AND NOT c.opt_out) AS consent
            FROM sales.contacts c LEFT JOIN sales.accounts a ON a.id = c.account_id WHERE true""" + w + " ORDER BY c.created_at, c.id LIMIT 5000").params(prm).query().listOfRows();
    }

    private Map<String, Object> segment(UUID id) {
        return jdbc.sql("SELECT * FROM marketing.segments WHERE id = :i").param("i", id).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Segment"));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> previewSegment(UUID id) {
        CrmPrincipal.require().need("campaign.read");
        List<Map<String, Object>> rows = resolve(segment(id));
        long consented = rows.stream().filter(r -> Boolean.TRUE.equals(r.get("consent")) && r.get("email") != null).count();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", rows.size()); out.put("canBeEmailed", consented); out.put("withoutConsent", rows.size() - consented);
        out.put("sample", Rows.api(rows.stream().limit(10).toList()));
        return out;
    }

    @Transactional
    public Map<String, Object> addFromSegment(UUID campaignId) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("campaign.write");
        Map<String, Object> c = campaign(campaignId, true);
        requireOpen(c);
        if (c.get("segment_id") == null) throw ApiException.invalid("segmentId", "Choose a segment for this campaign first");
        Map<String, Object> seg = segment((UUID) c.get("segment_id"));
        boolean lead = "LEAD".equals(seg.get("entity"));
        int added = 0, skipped = 0;
        for (Map<String, Object> r : resolve(seg)) {
            if (insertMember(campaignId, lead ? (UUID) r.get("id") : null, lead ? null : (UUID) r.get("id"), "SEGMENT", p.userId())) added++; else skipped++;
        }
        audit.record("campaign.members.from_segment", "campaign", campaignId, Map.of("segmentId", seg.get("id").toString(), "added", added, "skipped", skipped));
        return Map.of("added", added, "skipped", skipped);
    }

    // ------------------------------------------------------------------ sending
    @Transactional
    public Map<String, Object> send(UUID campaignId) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("campaign.send");
        Map<String, Object> c = campaign(campaignId, true);
        if (!"ACTIVE".equals(c.get("status"))) throw ApiException.conflict("CAMPAIGN_NOT_ACTIVE", "Only an active campaign can be sent");
        if (!"EMAIL".equals(c.get("channel"))) throw ApiException.conflict("NOT_EMAIL", "Only e-mail campaigns are sent from here");
        if (c.get("template_id") == null) throw ApiException.invalid("templateId", "Choose an e-mail template first");
        Map<String, Object> tpl = jdbc.sql("SELECT subject, body, active FROM marketing.email_templates WHERE id = :i").param("i", c.get("template_id")).query().singleRow();
        if (!Boolean.TRUE.equals(tpl.get("active"))) throw ApiException.conflict("TEMPLATE_INACTIVE", "The campaign's template is switched off");
        String subject = (String) tpl.get("subject"), body = (String) tpl.get("body");
        if (!body.contains("{{unsubscribe_link}}")) throw ApiException.invalid("templateId", "The template must contain {{unsubscribe_link}} so that every recipient can opt out");

        List<Map<String, Object>> rows = jdbc.sql("""
            SELECT m.id, m.status, m.excluded_reason, m.unsubscribe_token, m.lead_id,
                   coalesce(l.name, trim(coalesce(c.first_name, '') || ' ' || c.last_name)) AS name, coalesce(c.first_name, split_part(l.name, ' ', 1)) AS first_name,
                   coalesce(l.email, c.email) AS email, coalesce(l.company, (SELECT a.name FROM sales.accounts a WHERE a.id = c.account_id)) AS company,
                   CASE WHEN m.lead_id IS NOT NULL THEN l.consent_marketing ELSE c.consent_email END AS consent, coalesce(c.opt_out, false) AS opt_out
            FROM marketing.campaign_members m
            LEFT JOIN sales.leads l ON l.id = m.lead_id LEFT JOIN sales.contacts c ON c.id = m.contact_id
            WHERE m.campaign_id = :c AND m.status IN ('ADDED','EXCLUDED') ORDER BY m.created_at, m.id FOR UPDATE OF m""").param("c", campaignId).query().listOfRows();
        int sent = 0, skipped = 0, failed = 0;
        for (Map<String, Object> r : rows) {
            String email = r.get("email") == null ? null : r.get("email").toString().trim();
            String reason = email == null || email.isEmpty() ? "NO_EMAIL" : Boolean.TRUE.equals(r.get("opt_out")) ? "OPTED_OUT" : !Boolean.TRUE.equals(r.get("consent")) ? "NO_CONSENT" : null;
            UUID id = (UUID) r.get("id");
            if (reason != null) {
                skipped++;
                if (!reason.equals(r.get("excluded_reason")))   // log a change of reason once, not on every send
                    event(campaignId, id, "SKIPPED", reason, null, p.userId());
                jdbc.sql("UPDATE marketing.campaign_members SET status = 'EXCLUDED', excluded_reason = :r WHERE id = :i").param("r", reason).param("i", id).update();
                continue;
            }
            Map<String, String> vars = new HashMap<>();
            vars.put("name", str(r.get("name"))); vars.put("first_name", str(r.get("first_name"))); vars.put("company", str(r.get("company"))); vars.put("email", email);
            vars.put("unsubscribe_link", baseUrl + "/api/v1/public/unsubscribe/" + r.get("unsubscribe_token"));
            String ref;
            try { ref = mail.send(email, render(subject, vars), render(body, vars), vars.get("unsubscribe_link")); }
            catch (RuntimeException ex) {       // refused by the mail server: not sent, stays in the list and is tried again by the next send
                failed++;
                String why = String.valueOf(ex.getMessage());
                event(campaignId, id, "FAILED", why.substring(0, Math.min(300, why.length())), mail.name(), p.userId());
                continue;
            }
            jdbc.sql("UPDATE marketing.campaign_members SET status = 'SENT', excluded_reason = NULL, sent_at = now() WHERE id = :i").param("i", id).update();
            event(campaignId, id, "SENT", ref, mail.name(), p.userId());
            sent++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sent", sent); out.put("skipped", skipped); out.put("failed", failed); out.put("provider", mail.name()); out.put("delivered", mail.delivers());
        audit.record("campaign.sent", "campaign", campaignId, Map.of("sent", sent, "skipped", skipped, "failed", failed, "provider", mail.name()));
        outbox.publish("campaign.sent", "campaign", campaignId, Map.of("id", campaignId, "sent", sent, "skipped", skipped));
        return out;
    }

    static String render(String text, Map<String, String> vars) {
        String out = text;
        for (Map.Entry<String, String> e : vars.entrySet()) out = out.replace("{{" + e.getKey() + "}}", e.getValue() == null ? "" : e.getValue());
        return out;
    }
    private static String str(Object o) { return o == null ? "" : o.toString(); }

    public Map<String, Object> mailStatus() {
        return Map.of("provider", mail.name(), "delivers", mail.delivers());
    }

    private void event(UUID campaign, UUID member, String kind, String detail, String provider, UUID actor) {
        jdbc.sql("INSERT INTO marketing.campaign_events (tenant_id, campaign_id, member_id, kind, detail, provider, actor_id) VALUES (platform.current_tenant(), :c, :m, :k, :d, :p, :a)")
            .param("c", campaign).param("m", member).param("k", kind).param("d", detail).param("p", provider).param("a", actor).update();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> events(UUID campaignId, Map<String, String> q) {
        CrmPrincipal.require().need("campaign.read");
        campaign(campaignId, false);
        int page = Math.max(0, intOf(q.get("page"), 0)), size = Math.min(200, Math.max(1, intOf(q.get("size"), 50)));
        long total = jdbc.sql("SELECT count(*) FROM marketing.campaign_events WHERE campaign_id = :c").param("c", campaignId).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("""
            SELECT e.id, e.kind, e.detail, e.provider, e.occurred_at, e.member_id,
                   coalesce(l.name, trim(coalesce(c.first_name, '') || ' ' || c.last_name)) AS name
            FROM marketing.campaign_events e JOIN marketing.campaign_members m ON m.id = e.member_id
            LEFT JOIN sales.leads l ON l.id = m.lead_id LEFT JOIN sales.contacts c ON c.id = m.contact_id
            WHERE e.campaign_id = :c ORDER BY e.occurred_at DESC, e.id LIMIT :lim OFFSET :off""").param("c", campaignId).param("lim", size).param("off", page * size).query().listOfRows();
        return Rows.pageOf(Rows.api(rows), page, size, total);
    }

    @Transactional
    public Map<String, Object> respond(UUID campaignId, UUID memberId) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("campaign.write");
        campaign(campaignId, true);
        Map<String, Object> m = jdbc.sql("SELECT status, responded_at FROM marketing.campaign_members WHERE id = :m AND campaign_id = :c FOR UPDATE").param("m", memberId).param("c", campaignId)
            .query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Member"));
        if ("EXCLUDED".equals(m.get("status"))) throw ApiException.conflict("MEMBER_EXCLUDED", "This recipient was excluded from the campaign");
        if (m.get("responded_at") == null) {
            jdbc.sql("UPDATE marketing.campaign_members SET status = 'RESPONDED', responded_at = now() WHERE id = :m").param("m", memberId).update();
            event(campaignId, memberId, "RESPONDED", "Marked by a user", null, p.userId());
            outbox.publish("campaign.responded", "campaign", campaignId, Map.of("id", campaignId, "memberId", memberId));
        }
        return Map.of("memberId", memberId, "status", "RESPONDED");
    }

    // ------------------------------------------------------------------ reporting
    private static final String PERF = """
        SELECT c.id, c.name, c.status, c.channel, c.currency, c.budget,
               coalesce(m.members, 0) AS members, coalesce(m.sent, 0) AS sent, coalesce(m.responded, 0) AS responded, coalesce(m.excluded, 0) AS excluded,
               coalesce(l.leads, 0) AS leads, coalesce(l.qualified, 0) AS qualified, coalesce(l.converted, 0) AS converted,
               coalesce(l.won_count, 0) AS won_count, coalesce(l.won_amount, 0) AS won_amount, coalesce(k.spent, 0) AS spent
        FROM marketing.campaigns c
        LEFT JOIN (SELECT campaign_id, count(*) AS members, count(*) FILTER (WHERE sent_at IS NOT NULL) AS sent,
                          count(*) FILTER (WHERE responded_at IS NOT NULL) AS responded, count(*) FILTER (WHERE status = 'EXCLUDED') AS excluded
                   FROM marketing.campaign_members GROUP BY campaign_id) m ON m.campaign_id = c.id
        LEFT JOIN (SELECT x.campaign_id, count(*) AS leads, count(*) FILTER (WHERE x.status IN ('QUALIFIED','CONVERTED')) AS qualified,
                          count(*) FILTER (WHERE x.status = 'CONVERTED') AS converted, count(o.id) FILTER (WHERE o.status = 'WON') AS won_count,
                          coalesce(sum(o.amount) FILTER (WHERE o.status = 'WON'), 0) AS won_amount
                   FROM sales.leads x LEFT JOIN sales.opportunities o ON o.id = x.converted_opportunity_id
                   WHERE x.campaign_id IS NOT NULL GROUP BY x.campaign_id) l ON l.campaign_id = c.id
        LEFT JOIN (SELECT campaign_id, sum(amount) AS spent FROM marketing.campaign_costs GROUP BY campaign_id) k ON k.campaign_id = c.id""";

    private static Map<String, Object> derive(Map<String, Object> r) {
        Map<String, Object> o = new LinkedHashMap<>(r);
        BigDecimal spent = (BigDecimal) r.get("spent"), won = (BigDecimal) r.get("won_amount");
        long sent = ((Number) r.get("sent")).longValue(), responded = ((Number) r.get("responded")).longValue(), leads = ((Number) r.get("leads")).longValue();
        o.put("response_rate", sent == 0 ? null : BigDecimal.valueOf(responded * 100.0 / sent).setScale(1, RoundingMode.HALF_UP));
        o.put("cost_per_lead", leads == 0 || spent.signum() == 0 ? null : spent.divide(BigDecimal.valueOf(leads), 2, RoundingMode.HALF_UP));
        o.put("roi_pct", spent.signum() == 0 ? null : won.subtract(spent).multiply(BigDecimal.valueOf(100)).divide(spent, 1, RoundingMode.HALF_UP));
        return o;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> performance(UUID campaignId) {
        CrmPrincipal.require().need("campaign.read");
        List<Map<String, Object>> r = jdbc.sql(PERF + " WHERE c.id = :c").param("c", campaignId).query().listOfRows();
        if (r.isEmpty()) throw ApiException.notFound("Campaign");
        return Rows.api(derive(r.get(0)));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> dashboard() {
        CrmPrincipal.require().need("campaign.read");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql(PERF + " ORDER BY c.created_at DESC LIMIT 100").query().listOfRows()) rows.add(derive(r));
        Map<String, Object> t = new LinkedHashMap<>();
        for (String k : List.of("members", "sent", "responded", "leads", "qualified", "converted", "won_count"))
            t.put(Rows.camel(k), rows.stream().mapToLong(r -> ((Number) r.get(k)).longValue()).sum());
        BigDecimal spent = rows.stream().map(r -> (BigDecimal) r.get("spent")).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal won = rows.stream().map(r -> (BigDecimal) r.get("won_amount")).reduce(BigDecimal.ZERO, BigDecimal::add);
        t.put("spent", spent); t.put("wonAmount", won);
        t.put("active", rows.stream().filter(r -> "ACTIVE".equals(r.get("status"))).count());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totals", t); out.put("campaigns", Rows.api(rows));
        out.put("note", "Amounts are added as entered; no currency conversion is applied.");
        return out;
    }

    // ------------------------------------------------------------------ public: web forms
    /** What the form page needs to render itself. Unknown, switched-off and suspended-tenant forms look identical (404). */
    public Map<String, Object> formInfo(String key) {
        Map<String, Object> f = form(key);
        return Map.of("name", f.get("name"), "consentText", f.get("consent_text"), "requirePhone", f.get("require_phone"));
    }

    private Map<String, Object> form(String key) {
        if (key == null || !key.matches("[0-9a-f]{20,64}")) throw ApiException.notFound("Form");
        List<Map<String, Object>> r = jdbc.sql("SELECT * FROM marketing.resolve_form(:k)").param("k", key).query().listOfRows();
        if (r.isEmpty() || !Boolean.TRUE.equals(r.get(0).get("active")) || !Boolean.TRUE.equals(r.get(0).get("tenant_active"))) throw ApiException.notFound("Form");
        return r.get(0);
    }

    public Map<String, Object> submitForm(String key, FormIn in, String ip) {
        Map<String, Object> f = form(key);
        UUID tenant = (UUID) f.get("tenant_id");
        if (!limiter.allow(key + "|" + ip)) throw new ApiException(429, "RATE_LIMITED", "Too many submissions, please try again later");
        if (in == null) throw ApiException.bad("Missing form data");
        String name = clean(in.name()), email = clean(in.email()), phone = clean(in.phone()), company = clean(in.company()), message = clean(in.message());
        List<Map<String, String>> errs = new ArrayList<>();
        if (name == null || name.length() > 200) errs.add(Map.of("field", "name", "message", "Please enter your name (up to 200 characters)"));
        if (email == null || email.length() > 254 || !EMAIL.matcher(email).matches()) errs.add(Map.of("field", "email", "message", "Please enter a valid e-mail address"));
        if (phone != null && (phone.length() > 40 || !phone.matches("[0-9+()\\-.\\s]+"))) errs.add(Map.of("field", "phone", "message", "Please enter a valid phone number"));
        if (phone == null && Boolean.TRUE.equals(f.get("require_phone"))) errs.add(Map.of("field", "phone", "message", "A phone number is required"));
        if (company != null && company.length() > 200) errs.add(Map.of("field", "company", "message", "At most 200 characters"));
        if (message != null && message.length() > 4000) errs.add(Map.of("field", "message", "message", "At most 4000 characters"));
        if (!Boolean.TRUE.equals(in.consent())) errs.add(Map.of("field", "consent", "message", "Please tick the box to agree to be contacted"));
        if (!errs.isEmpty()) throw new ApiException(422, "VALIDATION_FAILED", "Validation failed", errs);
        // spam trap: a real visitor never sees the hidden "website" field. Bots get the normal success answer and nothing is stored.
        if (in.website() != null && !in.website().isBlank()) return Map.of("message", f.get("success_message"));

        TenantContext.run(tenant, () -> tx.executeWithoutResult(s -> createLead(f, name, email, phone, company, message)));
        return Map.of("message", f.get("success_message"));
    }

    private void createLead(Map<String, Object> f, String name, String email, String phone, String company, String message) {
        UUID campaign = (UUID) f.get("campaign_id"), source = (UUID) f.get("source_id");
        Map<String, Object> camp = campaign == null ? null : jdbc.sql("SELECT status, source_id FROM marketing.campaigns WHERE id = :c").param("c", campaign).query().listOfRows().stream().findFirst().orElse(null);
        if (source == null && camp != null) source = (UUID) camp.get("source_id");
        Map<String, Object> v = new HashMap<>();
        v.put("email", email); v.put("phone", phone); v.put("company", company); v.put("requirements", message); v.put("source_id", source); v.put("consent_marketing", true);
        UUID id = UUID.randomUUID();
        UUID dup = leadHook.duplicateOf(null, email, phone);
        jdbc.sql("""
            INSERT INTO sales.leads (id, tenant_id, name, company, email, phone, requirements, source_id, campaign_id, consent_marketing, consent_at, score, duplicate_of)
            VALUES (:id, platform.current_tenant(), :n, :co, :e, :p, :r, :s, :c, true, :now, :sc, :d)""")
            .param("id", id).param("n", name).param("co", company).param("e", email).param("p", phone).param("r", message).param("s", source).param("c", campaign)
            .param("now", OffsetDateTime.now()).param("sc", LeadHook.score(v)).param("d", dup).update();
        jdbc.sql("INSERT INTO sales.lead_status_history (tenant_id, lead_id, from_status, to_status, reason) VALUES (platform.current_tenant(), :l, NULL, 'NEW', 'Captured by a web form')").param("l", id).update();
        if (campaign != null && camp != null && !Set.of("COMPLETED", "CANCELLED").contains(camp.get("status"))) {
            UUID member = jdbc.sql("""
                INSERT INTO marketing.campaign_members (tenant_id, campaign_id, lead_id, origin, status, responded_at)
                VALUES (platform.current_tenant(), :c, :l, 'FORM', 'RESPONDED', now()) ON CONFLICT DO NOTHING RETURNING id""")
                .param("c", campaign).param("l", id).query(UUID.class).optional().orElse(null);
            if (member != null) event(campaign, member, "RESPONDED", "Submitted web form", null, null);
        }
        audit.record("lead.captured", "lead", id, Map.of("via", "web_form", "formId", f.get("form_id").toString()));
        outbox.publish("lead.created", "lead", id, Map.of("id", id));
    }

    // ------------------------------------------------------------------ public: unsubscribe
    public boolean unsubscribe(String token) {
        if (token == null || !token.matches("[0-9a-f]{20,64}")) return false;
        List<Map<String, Object>> r = jdbc.sql("SELECT * FROM marketing.resolve_member(:t)").param("t", token).query().listOfRows();
        if (r.isEmpty()) return false;
        TenantContext.run((UUID) r.get(0).get("tenant_id"), () -> tx.executeWithoutResult(s -> {
            UUID mid = (UUID) r.get(0).get("member_id");
            Map<String, Object> m = jdbc.sql("SELECT campaign_id, lead_id, contact_id, excluded_reason FROM marketing.campaign_members WHERE id = :m FOR UPDATE").param("m", mid).query().singleRow();
            if (m.get("contact_id") != null) jdbc.sql("UPDATE sales.contacts SET opt_out = true, updated_at = now() WHERE id = :i AND NOT opt_out").param("i", m.get("contact_id")).update();
            else jdbc.sql("UPDATE sales.leads SET consent_marketing = false, updated_at = now() WHERE id = :i").param("i", m.get("lead_id")).update();
            jdbc.sql("UPDATE marketing.campaign_members SET status = 'EXCLUDED', excluded_reason = 'OPTED_OUT' WHERE id = :m AND status <> 'RESPONDED'").param("m", mid).update();
            if (!"OPTED_OUT".equals(m.get("excluded_reason"))) {
                event((UUID) m.get("campaign_id"), mid, "UNSUBSCRIBED", "Recipient used the unsubscribe link", null, null);
                audit.record("contact.unsubscribed", m.get("contact_id") != null ? "contact" : "lead", m.get("contact_id") != null ? m.get("contact_id") : m.get("lead_id"), Map.of("campaignId", m.get("campaign_id").toString()));
            }
        }));
        return true;
    }

    // ------------------------------------------------------------------ helpers
    private Map<String, Object> campaign(UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM marketing.campaigns WHERE id = :i" + (lock ? " FOR UPDATE" : "")).param("i", id).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Campaign"));
    }
    private static void requireOpen(Map<String, Object> c) {
        if (Set.of("COMPLETED", "CANCELLED").contains(c.get("status"))) throw ApiException.conflict("CAMPAIGN_CLOSED", "This campaign is " + c.get("status").toString().toLowerCase());
    }
    private static String clean(String s) { if (s == null) return null; String t = s.trim(); return t.isEmpty() ? null : t; }
    private static int intOf(String s, int def) { try { return s == null ? def : Integer.parseInt(s); } catch (NumberFormatException e) { return def; } }
}
