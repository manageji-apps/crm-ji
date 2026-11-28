package com.crmji.sales;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.EntityDef;
import java.math.BigDecimal;
import java.sql.Array;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Opportunity rules: default pipeline/stage, stage-driven probability and status, stage entry rules, closed deals are read-only. */
@Component
public class OpportunityHook implements EntityDef.Hook {
    private final JdbcClient jdbc;
    public OpportunityHook(JdbcClient jdbc) { this.jdbc = jdbc; }

    @Override public void beforeCreate(Map<String, Object> v) {
        UUID pipeline = (UUID) v.get("pipeline_id"), stageId = (UUID) v.get("stage_id");
        Map<String, Object> stage;
        if (stageId != null) {
            stage = jdbc.sql("SELECT * FROM sales.pipeline_stages WHERE id = :s").param("s", stageId).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.invalid("stageId", "does not exist"));
            if (pipeline != null && !pipeline.equals(stage.get("pipeline_id"))) throw ApiException.invalid("stageId", "does not belong to the pipeline");
        } else {
            if (pipeline == null) pipeline = jdbc.sql("SELECT id FROM sales.pipelines WHERE is_default AND active").query(UUID.class).optional()
                .orElseThrow(() -> ApiException.invalid("pipelineId", "no default pipeline is configured"));
            stage = jdbc.sql("SELECT * FROM sales.pipeline_stages WHERE pipeline_id = :p ORDER BY position LIMIT 1").param("p", pipeline).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.invalid("pipelineId", "the pipeline has no stages"));
        }
        if (!"OPEN".equals(stage.get("stage_type"))) throw ApiException.invalid("stageId", "a new opportunity must start in an open stage");
        v.put("pipeline_id", stage.get("pipeline_id")); v.put("stage_id", stage.get("id"));
        v.put("probability", stage.get("probability")); v.put("status", "OPEN");
        v.putIfAbsent("forecast_category", forecast(((Number) stage.get("probability")).intValue()));
        checkStageRules(stage, v);
    }

    @Override public void afterCreate(Map<String, Object> row) {
        jdbc.sql("INSERT INTO sales.stage_history (tenant_id, opportunity_id, from_stage_id, to_stage_id, changed_by) VALUES (:t, :o, NULL, :s, :u)")
            .param("t", row.get("tenant_id")).param("o", row.get("id")).param("s", row.get("stage_id")).param("u", CrmPrincipal.require().userId()).update();
        link(row);
    }

    @Override public void beforeUpdate(Map<String, Object> existing, Map<String, Object> ch) {
        if (!"OPEN".equals(existing.get("status"))) throw ApiException.conflict("OPPORTUNITY_CLOSED", "A closed opportunity can no longer be edited");
    }
    @Override public void afterUpdate(Map<String, Object> before, Map<String, Object> after) { link(after); }

    private void link(Map<String, Object> row) {
        if (row.get("primary_contact_id") == null) return;
        jdbc.sql("INSERT INTO sales.opportunity_contacts (opportunity_id, contact_id, tenant_id, role) VALUES (:o, :c, :t, 'PRIMARY') ON CONFLICT DO NOTHING")
            .param("o", row.get("id")).param("c", row.get("primary_contact_id")).param("t", row.get("tenant_id")).update();
    }

    static String forecast(int probability) { return probability >= 75 ? "COMMIT" : probability >= 50 ? "BEST_CASE" : "PIPELINE"; }

    /** Stage entry rules (SRS 5.6): the stage lists the columns that must be filled before an opportunity may enter it. */
    @SuppressWarnings("unchecked")
    static void checkStageRules(Map<String, Object> stage, Map<String, Object> values) {
        Object rf = stage.get("required_fields");
        List<String> required;
        try { required = rf instanceof Array a ? List.of((String[]) a.getArray()) : List.of(); } catch (Exception e) { required = List.of(); }
        for (String col : required) {
            Object val = values.get(col);
            boolean missing = val == null || (val instanceof BigDecimal b && b.signum() <= 0);
            if (missing) throw ApiException.invalid(com.crmji.shared.Rows.camel(col), "is required to enter the stage \"" + stage.get("name") + "\"");
        }
    }
}
