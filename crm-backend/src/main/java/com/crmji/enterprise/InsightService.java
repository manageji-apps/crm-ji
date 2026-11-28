package com.crmji.enterprise;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Calendar range view with recurrence, the executive dashboard (SRS 13.3 - 13.5) and per-user saved searches (SRS 15). */
@Service
public class InsightService {
    private final JdbcClient jdbc;
    public InsightService(JdbcClient jdbc) { this.jdbc = jdbc; }

    // ------------------------------------------------------------------ calendar
    /** Own events, events shared with the team and events the caller is invited to; calendar.all sees everything. Recurring events are expanded inside the range. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> calendar(String from, String to) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("calendar.read");
        OffsetDateTime f, t;
        try { f = OffsetDateTime.parse(from); t = OffsetDateTime.parse(to); } catch (RuntimeException e) { throw ApiException.bad("from and to must be ISO date-times with an offset"); }
        if (!t.isAfter(f) || t.isAfter(f.plusDays(100))) throw ApiException.bad("The range must be positive and at most 100 days");
        List<Map<String, Object>> rows = jdbc.sql("""
            SELECT e.*, (SELECT u.full_name FROM identity.users u WHERE u.id = e.owner_id) AS owner_name FROM sales.calendar_events e
            WHERE e.status <> 'CANCELLED' AND (CAST(:all AS boolean) OR e.owner_id = :me OR e.shared OR e.attendee_ids @> to_jsonb(CAST(:meText AS text)))
              AND ((e.recurrence IS NULL AND e.starts_at < :to AND e.ends_at >= :from)
                OR (e.recurrence IS NOT NULL AND e.starts_at < :to AND (e.recurrence_until IS NULL OR e.recurrence_until >= CAST(:from AS date))))
            ORDER BY e.starts_at LIMIT 1000""")
            .param("all", p.has("calendar.all")).param("me", p.userId()).param("meText", p.userId().toString()).param("from", f).param("to", t).query().listOfRows();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> base = Rows.api(r);
            String rec = (String) r.get("recurrence");
            OffsetDateTime s = ((java.sql.Timestamp) r.get("starts_at")).toInstant().atOffset(ZoneOffset.UTC), e = ((java.sql.Timestamp) r.get("ends_at")).toInstant().atOffset(ZoneOffset.UTC);
            if (rec == null) { out.add(base); continue; }
            java.time.LocalDate until = r.get("recurrence_until") == null ? null : ((java.sql.Date) r.get("recurrence_until")).toLocalDate();
            for (int n = 0; n < 800; n++) {
                OffsetDateTime a = switch (rec) { case "DAILY" -> s.plusDays(n); case "WEEKLY" -> s.plusWeeks(n); default -> s.plusMonths(n); };
                if (!a.isBefore(t) || (until != null && a.toLocalDate().isAfter(until))) break;
                OffsetDateTime b = a.plus(java.time.Duration.between(s, e));
                if (b.isBefore(f)) continue;
                Map<String, Object> occ = new LinkedHashMap<>(base);
                occ.put("startsAt", Instant.from(a)); occ.put("endsAt", Instant.from(b)); occ.put("occurrence", n);
                out.add(occ);
            }
        }
        out.sort((x, y) -> toInstant(x.get("startsAt")).compareTo(toInstant(y.get("startsAt"))));
        return out;
    }
    private static Instant toInstant(Object v) { return v instanceof Instant i ? i : v instanceof java.sql.Timestamp ts ? ts.toInstant() : Instant.parse(v.toString()); }

    // ------------------------------------------------------------------ executive dashboard
    @Transactional(readOnly = true)
    public Map<String, Object> executive() {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("report.read");
        boolean allOpp = p.has("opportunity.all"), allLead = p.has("lead.all");
        Map<String, Object> opp = jdbc.sql("""
            SELECT count(*) FILTER (WHERE status = 'OPEN') AS open_count,
              COALESCE(sum(amount) FILTER (WHERE status = 'OPEN'), 0) AS pipeline_value,
              COALESCE(sum(amount * probability / 100.0) FILTER (WHERE status = 'OPEN'), 0) AS weighted_pipeline,
              count(*) FILTER (WHERE status = 'WON') AS won, count(*) FILTER (WHERE status = 'LOST') AS lost,
              COALESCE(sum(amount) FILTER (WHERE status = 'WON'), 0) AS won_value,
              COALESCE(avg(amount) FILTER (WHERE status = 'WON'), 0) AS avg_deal_size,
              COALESCE(avg(EXTRACT(EPOCH FROM (closed_at - created_at)) / 86400) FILTER (WHERE status = 'WON'), 0) AS avg_cycle_days,
              count(*) FILTER (WHERE status = 'OPEN' AND updated_at < now() - interval '15 days') AS neglected
            FROM sales.opportunities WHERE (CAST(:all AS boolean) OR owner_id = :me)""").param("all", allOpp).param("me", p.userId()).query().singleRow();
        long won = ((Number) opp.get("won")).longValue(), lost = ((Number) opp.get("lost")).longValue();
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> o = new LinkedHashMap<>(Rows.api(opp));
        o.put("winRatePct", won + lost == 0 ? 0 : Math.round(10000.0 * won / (won + lost)) / 100.0);
        out.put("opportunities", o);
        out.put("funnel", Rows.api(jdbc.sql("""
            SELECT s.name AS stage, s.position, count(o.id) AS deals, COALESCE(sum(o.amount), 0) AS value FROM sales.pipeline_stages s
            JOIN sales.pipelines pl ON pl.id = s.pipeline_id AND pl.is_default
            LEFT JOIN sales.opportunities o ON o.stage_id = s.id AND o.status = 'OPEN' AND (CAST(:all AS boolean) OR o.owner_id = :me)
            GROUP BY s.name, s.position ORDER BY s.position""").param("all", allOpp).param("me", p.userId()).query().listOfRows()));
        out.put("forecastByMonth", Rows.api(jdbc.sql("""
            SELECT to_char(date_trunc('month', expected_close_date), 'YYYY-MM') AS month, count(*) AS deals, COALESCE(sum(amount), 0) AS value, COALESCE(sum(amount * probability / 100.0), 0) AS weighted
            FROM sales.opportunities WHERE status = 'OPEN' AND expected_close_date IS NOT NULL AND (CAST(:all AS boolean) OR owner_id = :me) GROUP BY 1 ORDER BY 1 LIMIT 12""")
            .param("all", allOpp).param("me", p.userId()).query().listOfRows()));
        out.put("salesByOwner", Rows.api(jdbc.sql("""
            SELECT u.full_name AS owner, count(*) AS deals, COALESCE(sum(o.amount), 0) AS value FROM sales.opportunities o JOIN identity.users u ON u.id = o.owner_id
            WHERE o.status = 'WON' AND (CAST(:all AS boolean) OR o.owner_id = :me) GROUP BY u.full_name ORDER BY value DESC LIMIT 10""").param("all", allOpp).param("me", p.userId()).query().listOfRows()));
        out.put("leadSources", Rows.api(jdbc.sql("""
            SELECT COALESCE(s.name, 'Unknown') AS source, count(*) AS leads, count(*) FILTER (WHERE l.status = 'CONVERTED') AS converted,
                   CASE WHEN count(*) = 0 THEN 0 ELSE round(100.0 * count(*) FILTER (WHERE l.status = 'CONVERTED') / count(*), 1) END AS conversion_pct
            FROM sales.leads l LEFT JOIN sales.lead_sources s ON s.id = l.source_id WHERE (CAST(:all AS boolean) OR l.owner_id = :me) GROUP BY 1 ORDER BY leads DESC LIMIT 10""")
            .param("all", allLead).param("me", p.userId()).query().listOfRows()));
        out.put("leadAgeing", Rows.api(jdbc.sql("""
            SELECT bucket, count(*) AS leads FROM (SELECT CASE WHEN now() - created_at < interval '7 days' THEN '0-7 days' WHEN now() - created_at < interval '30 days' THEN '8-30 days'
              WHEN now() - created_at < interval '90 days' THEN '31-90 days' ELSE '90+ days' END AS bucket FROM sales.leads WHERE status IN ('NEW','CONTACTED','QUALIFIED')
              AND (CAST(:all AS boolean) OR owner_id = :me)) x GROUP BY bucket ORDER BY min(CASE bucket WHEN '0-7 days' THEN 1 WHEN '8-30 days' THEN 2 WHEN '31-90 days' THEN 3 ELSE 4 END)""")
            .param("all", allLead).param("me", p.userId()).query().listOfRows()));
        if (p.has("subscription.read")) out.put("recurringRevenue", jdbc.sql("""
            SELECT currency, round(COALESCE(sum(CASE billing_period WHEN 'MONTHLY' THEN amount WHEN 'QUARTERLY' THEN amount / 3 ELSE amount / 12 END), 0), 2) AS mrr
            FROM sales.subscriptions WHERE status IN ('ACTIVE','PAST_DUE') AND (CAST(:all AS boolean) OR owner_id = :me) GROUP BY currency""")
            .param("all", p.has("subscription.all")).param("me", p.userId()).query().listOfRows().stream().map(r -> {
                Map<String, Object> x = new LinkedHashMap<>(Rows.api(r)); x.put("arr", ((java.math.BigDecimal) r.get("mrr")).multiply(java.math.BigDecimal.valueOf(12))); return x; }).toList());
        if (p.has("contract.read")) out.put("contracts", Rows.api(jdbc.sql("""
            SELECT count(*) FILTER (WHERE status IN ('SIGNED','ACTIVE')) AS active,
                   count(*) FILTER (WHERE status IN ('SIGNED','ACTIVE') AND end_date BETWEEN current_date AND current_date + 60) AS expiring_60d,
                   count(*) FILTER (WHERE status = 'IN_REVIEW') AS in_review FROM sales.contracts WHERE (CAST(:all AS boolean) OR owner_id = :me)""")
            .param("all", p.has("contract.all")).param("me", p.userId()).query().singleRow()));
        if (p.has("order.read")) out.put("orders", Rows.api(jdbc.sql("""
            SELECT status, count(*) AS orders, COALESCE(sum(total), 0) AS value FROM sales.sales_orders WHERE (CAST(:all AS boolean) OR owner_id = :me) GROUP BY status ORDER BY status""")
            .param("all", p.has("order.all")).param("me", p.userId()).query().listOfRows()));
        return out;
    }

    // ------------------------------------------------------------------ saved searches
    @Transactional(readOnly = true)
    public List<Map<String, Object>> savedSearches() {
        return Rows.api(jdbc.sql("SELECT id, query, pinned, created_at FROM reporting.saved_searches WHERE user_id = :u ORDER BY pinned DESC, created_at DESC LIMIT 50").param("u", CrmPrincipal.require().userId()).query().listOfRows());
    }
    @Transactional
    public Map<String, Object> saveSearch(String query, boolean pinned) {
        CrmPrincipal p = CrmPrincipal.require();
        if (query == null || query.trim().length() < 2 || query.length() > 300) throw ApiException.invalid("query", "must have 2 to 300 characters");
        UUID id = jdbc.sql("INSERT INTO reporting.saved_searches (tenant_id, user_id, query, pinned) VALUES (:t, :u, :q, :p) RETURNING id")
            .param("t", com.crmji.shared.TenantContext.require()).param("u", p.userId()).param("q", query.trim()).param("p", pinned).query(UUID.class).single();
        return Rows.api(jdbc.sql("SELECT id, query, pinned, created_at FROM reporting.saved_searches WHERE id = :id").param("id", id).query().singleRow());
    }
    @Transactional
    public void deleteSearch(UUID id) {
        jdbc.sql("DELETE FROM reporting.saved_searches WHERE id = :id AND user_id = :u").param("id", id).param("u", CrmPrincipal.require().userId()).update();
    }
}
