package com.crmji.analytics;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Role-scoped sales dashboard (SRS 5.15): users with the "all" permission of a resource see tenant-wide figures for it,
 * everyone else sees only their own records. Sections the caller may not read are left out.
 */
@RestController
@RequestMapping("/api/v1/analytics")
public class DashboardController {
    private final JdbcClient jdbc;
    public DashboardController(JdbcClient jdbc) { this.jdbc = jdbc; }

    @GetMapping("/dashboards/sales")
    @Transactional(readOnly = true)
    public Map<String, Object> sales(@RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("report.read");
        OffsetDateTime f = date(from, LocalDate.now().withDayOfMonth(1), false), t = date(to, LocalDate.now(), true);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", Map.of("from", f.toString(), "to", t.toString()));
        out.put("scope", Map.of("opportunities", p.has("opportunity.all") ? "ALL" : "OWN", "leads", p.has("lead.all") ? "ALL" : "OWN", "activities", p.has("activity.all") ? "ALL" : "OWN"));

        if (p.has("opportunity.read")) {
            Map<String, Object> a = args(p, "opportunity.all", f, t);
            Map<String, Object> k = new LinkedHashMap<>(Rows.api(jdbc.sql("""
                SELECT count(*) FILTER (WHERE status = 'OPEN') AS open_deals,
                       coalesce(sum(amount) FILTER (WHERE status = 'OPEN'), 0) AS open_pipeline_value,
                       coalesce(round(sum(amount * probability / 100.0) FILTER (WHERE status = 'OPEN'), 2), 0) AS weighted_pipeline,
                       count(*) FILTER (WHERE status = 'WON' AND closed_at >= :f AND closed_at < :t) AS won_count,
                       coalesce(sum(amount) FILTER (WHERE status = 'WON' AND closed_at >= :f AND closed_at < :t), 0) AS won_value,
                       count(*) FILTER (WHERE status = 'LOST' AND closed_at >= :f AND closed_at < :t) AS lost_count
                FROM sales.opportunities WHERE (CAST(:all AS boolean) OR owner_id = :me)""").params(a).query().singleRow()));
            long won = ((Number) k.get("wonCount")).longValue(), lost = ((Number) k.get("lostCount")).longValue();
            k.put("winRatePercent", won + lost == 0 ? 0 : Math.round(won * 1000.0 / (won + lost)) / 10.0);
            out.put("opportunities", k);
            out.put("pipelineByStage", Rows.api(jdbc.sql("""
                SELECT s.name AS stage, s.position, count(o.id) AS deals, coalesce(sum(o.amount), 0) AS amount
                FROM sales.pipeline_stages s JOIN sales.pipelines pl ON pl.id = s.pipeline_id AND pl.is_default
                LEFT JOIN sales.opportunities o ON o.stage_id = s.id AND o.status = 'OPEN' AND (CAST(:all AS boolean) OR o.owner_id = :me)
                WHERE s.stage_type = 'OPEN' GROUP BY s.id, s.name, s.position ORDER BY s.position""").params(a).query().listOfRows()));
            out.put("topOpportunities", Rows.api(jdbc.sql("""
                SELECT o.id, o.name, o.amount, o.currency, o.expected_close_date, o.probability,
                       (SELECT name FROM sales.accounts a WHERE a.id = o.account_id) AS account_name
                FROM sales.opportunities o WHERE o.status = 'OPEN' AND (CAST(:all AS boolean) OR o.owner_id = :me) ORDER BY o.amount DESC LIMIT 5""").params(a).query().listOfRows()));
            out.put("wonByMonth", Rows.api(jdbc.sql("""
                SELECT to_char(date_trunc('month', closed_at), 'YYYY-MM') AS month, count(*) AS deals, coalesce(sum(amount), 0) AS amount
                FROM sales.opportunities WHERE status = 'WON' AND closed_at >= date_trunc('month', now()) - interval '5 months'
                  AND (CAST(:all AS boolean) OR owner_id = :me) GROUP BY 1 ORDER BY 1""").params(a).query().listOfRows()));
        }
        if (p.has("lead.read")) {
            Map<String, Object> a = args(p, "lead.all", f, t);
            out.put("leads", Rows.api(jdbc.sql("""
                SELECT count(*) FILTER (WHERE created_at >= :f AND created_at < :t) AS new_leads,
                       count(*) FILTER (WHERE status IN ('NEW','CONTACTED')) AS open_leads,
                       count(*) FILTER (WHERE status = 'QUALIFIED') AS qualified,
                       count(*) FILTER (WHERE status = 'CONVERTED' AND updated_at >= :f AND updated_at < :t) AS converted,
                       count(*) FILTER (WHERE status IN ('NEW','CONTACTED') AND response_due_at < now() AND first_contact_at IS NULL) AS response_overdue
                FROM sales.leads WHERE (CAST(:all AS boolean) OR owner_id = :me)""").params(a).query().singleRow()));
            out.put("leadsByStatus", Rows.api(jdbc.sql("SELECT status, count(*) AS count FROM sales.leads WHERE (CAST(:all AS boolean) OR owner_id = :me) GROUP BY status ORDER BY 2 DESC").params(a).query().listOfRows()));
            out.put("leadsBySource", Rows.api(jdbc.sql("""
                SELECT coalesce(s.name, 'Unknown') AS source, count(*) AS count FROM sales.leads l LEFT JOIN sales.lead_sources s ON s.id = l.source_id
                WHERE l.created_at >= :f AND l.created_at < :t AND (CAST(:all AS boolean) OR l.owner_id = :me) GROUP BY 1 ORDER BY 2 DESC""").params(a).query().listOfRows()));
        }
        if (p.has("activity.read")) {
            Map<String, Object> a = args(p, "activity.all", f, t);
            out.put("activities", Rows.api(jdbc.sql("""
                SELECT count(*) FILTER (WHERE status = 'OPEN' AND due_at < now()) AS overdue_tasks,
                       count(*) FILTER (WHERE status = 'OPEN' AND due_at >= date_trunc('day', now()) AND due_at < date_trunc('day', now()) + interval '1 day') AS due_today,
                       count(*) FILTER (WHERE status = 'COMPLETED' AND completed_at >= :f AND completed_at < :t) AS completed_in_period
                FROM sales.activities WHERE (CAST(:all AS boolean) OR owner_id = :me)""").params(a).query().singleRow()));
        }
        return out;
    }

    private static Map<String, Object> args(CrmPrincipal p, String allPerm, OffsetDateTime f, OffsetDateTime t) {
        Map<String, Object> a = new HashMap<>();
        a.put("all", p.has(allPerm)); a.put("me", p.userId()); a.put("f", f); a.put("t", t);
        return a;
    }
    private static OffsetDateTime date(String s, LocalDate def, boolean endExclusive) {
        try {
            LocalDate d = s == null || s.isBlank() ? def : LocalDate.parse(s);
            return d.plusDays(endExclusive ? 1 : 0).atStartOfDay().atOffset(ZoneOffset.UTC);
        } catch (java.time.format.DateTimeParseException e) { throw ApiException.bad("Invalid date: " + s); }
    }
}
