package com.crmji.sales;

import com.crmji.audit.AuditService;
import com.crmji.integration.OutboxService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.CrudService;
import com.crmji.shared.EntityRegistry;
import com.crmji.shared.Rows;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OpportunityService {
    public record StageChange(UUID stageId, String note, String lostReason, String winReason, Integer version) {}

    private final JdbcClient jdbc;
    private final CrudService crud;
    private final EntityRegistry reg;
    private final AuditService audit;
    private final OutboxService outbox;
    public OpportunityService(JdbcClient jdbc, CrudService crud, EntityRegistry reg, AuditService audit, OutboxService outbox) {
        this.jdbc = jdbc; this.crud = crud; this.reg = reg; this.audit = audit; this.outbox = outbox;
    }

    @Transactional
    public Map<String, Object> changeStage(UUID id, StageChange req) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("opportunity.write");
        var def = reg.require("opportunities");
        Map<String, Object> opp = crud.load(def, id, true);
        if (!"OPEN".equals(opp.get("status"))) throw ApiException.conflict("OPPORTUNITY_CLOSED", "The opportunity is already closed");
        if (req.version() != null && req.version() != ((Number) opp.get("version")).intValue())
            throw ApiException.conflict("VERSION_CONFLICT", "The record was changed by someone else. Reload it and try again.");
        Map<String, Object> stage = jdbc.sql("SELECT * FROM sales.pipeline_stages WHERE id = :s").param("s", req.stageId()).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.invalid("stageId", "does not exist"));
        if (!stage.get("pipeline_id").equals(opp.get("pipeline_id"))) throw ApiException.invalid("stageId", "does not belong to the opportunity's pipeline");
        if (stage.get("id").equals(opp.get("stage_id"))) throw ApiException.conflict("SAME_STAGE", "The opportunity is already in this stage");
        String type = (String) stage.get("stage_type");
        if ("LOST".equals(type) && (req.lostReason() == null || req.lostReason().isBlank())) throw ApiException.invalid("lostReason", "is required when closing as lost");
        OpportunityHook.checkStageRules(stage, opp);

        int prob = ((Number) stage.get("probability")).intValue();
        String status = "WON".equals(type) ? "WON" : "LOST".equals(type) ? "LOST" : "OPEN";
        String forecast = "WON".equals(type) ? "CLOSED" : "LOST".equals(type) ? "OMITTED" : OpportunityHook.forecast(prob);
        Map<String, Object> row = jdbc.sql("""
            UPDATE sales.opportunities SET stage_id = :s, probability = :pr, status = CAST(:st AS text), forecast_category = :fc,
              closed_at = CASE WHEN CAST(:st AS text) = 'OPEN' THEN NULL ELSE now() END,
              win_reason = CASE WHEN CAST(:st AS text) = 'WON' THEN CAST(:win AS text) ELSE NULL END, lost_reason = CASE WHEN CAST(:st AS text) = 'LOST' THEN CAST(:lost AS text) ELSE NULL END,
              version = version + 1, updated_at = now(), updated_by = :u
            WHERE id = :id RETURNING *""")
            .param("s", req.stageId()).param("pr", prob).param("st", status).param("fc", forecast).param("win", req.winReason())
            .param("lost", req.lostReason()).param("u", p.userId()).param("id", id).query().singleRow();
        jdbc.sql("INSERT INTO sales.stage_history (tenant_id, opportunity_id, from_stage_id, to_stage_id, note, changed_by) VALUES (:t, :o, :f, :s, :n, :u)")
            .param("t", opp.get("tenant_id")).param("o", id).param("f", opp.get("stage_id")).param("s", req.stageId()).param("n", req.note()).param("u", p.userId()).update();
        if ("WON".equals(status))
            jdbc.sql("UPDATE sales.accounts SET type = CASE WHEN type = 'PROSPECT' THEN 'CUSTOMER' ELSE type END, last_activity_at = now() WHERE id = :a")
                .param("a", opp.get("account_id")).update();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id); data.put("fromStageId", opp.get("stage_id")); data.put("toStageId", req.stageId()); data.put("status", status);
        audit.record("opportunity.stage.changed", "opportunity", id, Map.of("stageId", opp.get("stage_id"), "status", opp.get("status")),
            Map.of("stageId", req.stageId(), "status", status));
        outbox.publish("opportunity.stage.changed", "opportunity", id, data);
        if (!"OPEN".equals(status)) outbox.publish("opportunity." + status.toLowerCase(), "opportunity", id, Map.of("id", id, "amount", row.get("amount"), "accountId", row.get("account_id")));
        return crud.get(def, id);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> history(UUID id) {
        crud.get(reg.require("opportunities"), id);   // visibility check
        return Rows.api(jdbc.sql("""
            SELECT h.*, (SELECT name FROM sales.pipeline_stages s WHERE s.id = h.from_stage_id) AS from_stage,
                   (SELECT name FROM sales.pipeline_stages s WHERE s.id = h.to_stage_id) AS to_stage,
                   (SELECT full_name FROM identity.users u WHERE u.id = h.changed_by) AS changed_by_name
            FROM sales.stage_history h WHERE h.opportunity_id = :o ORDER BY h.changed_at""").param("o", id).query().listOfRows());
    }

    /** Weighted forecast by expected close month and by forecast category, scoped to the caller's visibility. */
    @Transactional(readOnly = true)
    public Map<String, Object> forecast() {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("opportunity.read");
        boolean all = p.has("opportunity.all");
        String scope = " AND (CAST(:all AS boolean) OR owner_id = :me)";
        List<Map<String, Object>> byMonth = jdbc.sql("""
            SELECT to_char(date_trunc('month', expected_close_date), 'YYYY-MM') AS month, count(*) AS deals, sum(amount) AS amount,
                   round(sum(amount * probability / 100.0), 2) AS weighted
            FROM sales.opportunities WHERE status = 'OPEN' AND expected_close_date IS NOT NULL""" + scope + " GROUP BY 1 ORDER BY 1")
            .param("all", all).param("me", p.userId()).query().listOfRows();
        List<Map<String, Object>> byCat = jdbc.sql("""
            SELECT forecast_category, count(*) AS deals, sum(amount) AS amount, round(sum(amount * probability / 100.0), 2) AS weighted
            FROM sales.opportunities WHERE status = 'OPEN'""" + scope + " GROUP BY 1 ORDER BY 1")
            .param("all", all).param("me", p.userId()).query().listOfRows();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byMonth", Rows.api(byMonth)); out.put("byCategory", Rows.api(byCat));
        return out;
    }

    /** Kanban board: every stage of a pipeline with the caller's visible open opportunities. */
    @Transactional(readOnly = true)
    public Map<String, Object> board(UUID pipelineId) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("opportunity.read");
        Map<String, Object> pipe = jdbc.sql("SELECT id, name FROM sales.pipelines WHERE id = :p").param("p", pipelineId).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.notFound("Pipeline"));
        List<Map<String, Object>> stages = new ArrayList<>();
        for (Map<String, Object> s : jdbc.sql("SELECT * FROM sales.pipeline_stages WHERE pipeline_id = :p ORDER BY position").param("p", pipelineId).query().listOfRows()) {
            List<Map<String, Object>> opps = jdbc.sql("""
                SELECT o.id, o.name, o.amount, o.currency, o.expected_close_date, o.probability, o.status, o.owner_id, o.version,
                       (SELECT a.name FROM sales.accounts a WHERE a.id = o.account_id) AS account_name,
                       (SELECT u.full_name FROM identity.users u WHERE u.id = o.owner_id) AS owner_name
                FROM sales.opportunities o WHERE o.stage_id = :s AND (CAST(:all AS boolean) OR o.owner_id = :me)
                  AND (o.status = 'OPEN' OR o.closed_at > now() - interval '30 days') ORDER BY o.amount DESC LIMIT 200""")
                .param("s", s.get("id")).param("all", p.has("opportunity.all")).param("me", p.userId()).query().listOfRows();
            Map<String, Object> st = new LinkedHashMap<>(Rows.api(s));
            st.put("opportunities", Rows.api(opps));
            st.put("total", opps.stream().map(o -> (java.math.BigDecimal) o.get("amount")).reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add));
            stages.add(st);
        }
        return Map.of("pipeline", Rows.api(pipe), "stages", stages);
    }
}
