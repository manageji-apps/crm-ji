package com.crmji.analytics;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Global search (SRS 5.14). PostgreSQL trigram search for the Essential profile; the OpenSearch adapter replaces the query
 * layer in the Advanced profile. Every result set is limited to what the caller may read, including record ownership.
 */
@RestController
@RequestMapping("/api/v1/search")
public class SearchController {
    private final JdbcClient jdbc;
    public SearchController(JdbcClient jdbc) { this.jdbc = jdbc; }

    @GetMapping
    @Transactional(readOnly = true)
    public Map<String, Object> search(@RequestParam String q, @RequestParam(defaultValue = "5") int limit) {
        CrmPrincipal p = CrmPrincipal.require();
        String term = q == null ? "" : q.trim().toLowerCase();
        if (term.length() < 2) throw ApiException.invalid("q", "must have at least 2 characters");
        String like = "%" + term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        int lim = Math.min(20, Math.max(1, limit));
        Map<String, Object> out = new LinkedHashMap<>();
        if (p.has("lead.read")) out.put("leads", run(p, "lead.all", """
            SELECT id, name, company, email, phone, status FROM sales.leads WHERE (lower(name) LIKE :q ESCAPE '\\' OR lower(coalesce(company,'')) LIKE :q ESCAPE '\\'
              OR lower(coalesce(email,'')) LIKE :q ESCAPE '\\' OR coalesce(phone,'') LIKE :q ESCAPE '\\') AND (CAST(:all AS boolean) OR owner_id = :me) ORDER BY updated_at DESC LIMIT :lim""", like, lim));
        if (p.has("account.read")) out.put("accounts", run(p, "account.all", """
            SELECT id, name, industry, city, type FROM sales.accounts WHERE (lower(name) LIKE :q ESCAPE '\\' OR lower(coalesce(email,'')) LIKE :q ESCAPE '\\'
              OR coalesce(phone,'') LIKE :q ESCAPE '\\') AND (CAST(:all AS boolean) OR owner_id = :me) ORDER BY updated_at DESC LIMIT :lim""", like, lim));
        if (p.has("contact.read")) out.put("contacts", run(p, "contact.all", """
            SELECT id, first_name, last_name, email, phone, job_title, account_id FROM sales.contacts
            WHERE (lower(coalesce(first_name,'') || ' ' || last_name) LIKE :q ESCAPE '\\' OR lower(coalesce(email,'')) LIKE :q ESCAPE '\\'
              OR coalesce(phone,'') LIKE :q ESCAPE '\\' OR coalesce(mobile,'') LIKE :q ESCAPE '\\') AND (CAST(:all AS boolean) OR owner_id = :me) ORDER BY updated_at DESC LIMIT :lim""", like, lim));
        if (p.has("opportunity.read")) out.put("opportunities", run(p, "opportunity.all", """
            SELECT id, name, amount, currency, status, account_id FROM sales.opportunities WHERE lower(name) LIKE :q ESCAPE '\\'
              AND (CAST(:all AS boolean) OR owner_id = :me) ORDER BY updated_at DESC LIMIT :lim""", like, lim));
        if (p.has("ticket.read")) out.put("tickets", run(p, "ticket.all", """
            SELECT id, number, subject, status, priority FROM support.tickets t
            WHERE (lower(number || ' ' || subject) LIKE :q ESCAPE '\\' OR lower(coalesce(requester_email,'')) LIKE :q ESCAPE '\\')
              AND (CAST(:all AS boolean) OR t.assignee_id = :me OR t.created_by = :me OR t.assignee_id IS NULL) ORDER BY updated_at DESC LIMIT :lim""", like, lim));
        if (p.has("contract.read")) out.put("contracts", run(p, "contract.all", """
            SELECT id, number, title, status, end_date FROM sales.contracts WHERE lower(number || ' ' || title) LIKE :q ESCAPE '\\'
              AND (CAST(:all AS boolean) OR owner_id = :me) ORDER BY updated_at DESC LIMIT :lim""", like, lim));
        if (p.has("order.read")) out.put("orders", run(p, "order.all", """
            SELECT id, number, status, total, currency FROM sales.sales_orders WHERE lower(number) LIKE :q ESCAPE '\\'
              AND (CAST(:all AS boolean) OR owner_id = :me) ORDER BY updated_at DESC LIMIT :lim""", like, lim));
        if (p.has("partner.read")) out.put("partners", run(p, "partner.read", """
            SELECT id, name, kind, status FROM sales.partners WHERE (lower(name) LIKE :q ESCAPE '\\' OR lower(coalesce(email,'')) LIKE :q ESCAPE '\\')
              AND (CAST(:all AS boolean) OR true) ORDER BY updated_at DESC LIMIT :lim""", like, lim));
        return out;
    }

    private Object run(CrmPrincipal p, String allPerm, String sql, String like, int lim) {
        return Rows.api(jdbc.sql(sql).param("q", like).param("all", p.has(allPerm)).param("me", p.userId()).param("lim", lim).query().listOfRows());
    }
}
