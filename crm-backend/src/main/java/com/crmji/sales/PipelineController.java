package com.crmji.sales;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Multiple configurable sales pipelines and stages (SRS 5.6). Reading is open to every user; changes need pipeline.write. */
@RestController
@RequestMapping("/api/v1/pipelines")
public class PipelineController {
    private static final Set<String> STAGE_RULE_FIELDS = Set.of("amount", "expected_close_date", "primary_contact_id", "next_action_date", "competitor");

    public record StageIn(@NotBlank @Size(max = 100) String name, @NotNull @Min(0) @Max(100) Integer probability, @Min(0) Integer expectedDays,
                          String stageType, List<String> requiredFields) {}
    public record PipelineIn(@NotBlank @Size(max = 100) String name, Boolean isDefault, @NotNull @Size(min = 2) List<@Valid StageIn> stages) {}
    public record PipelinePatch(@Size(max = 100) String name, Boolean active, Boolean isDefault) {}
    public record StagePatch(@Size(max = 100) String name, @Min(0) @Max(100) Integer probability, @Min(0) Integer expectedDays, List<String> requiredFields) {}

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final OpportunityService opps;
    public PipelineController(JdbcClient jdbc, AuditService audit, OpportunityService opps) { this.jdbc = jdbc; this.audit = audit; this.opps = opps; }

    @GetMapping
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : jdbc.sql("SELECT * FROM sales.pipelines ORDER BY is_default DESC, name").query().listOfRows()) out.add(withStages(p));
        return out;
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public Map<String, Object> get(@PathVariable UUID id) { return withStages(pipeline(id)); }

    @GetMapping("/{id}/board")
    public Map<String, Object> board(@PathVariable UUID id) { return opps.board(id); }

    @PostMapping
    @Transactional
    public ResponseEntity<Map<String, Object>> create(@Valid @RequestBody PipelineIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("pipeline.write");
        validateStages(in.stages());
        UUID id = UUID.randomUUID();
        boolean makeDefault = Boolean.TRUE.equals(in.isDefault());
        if (makeDefault) jdbc.sql("UPDATE sales.pipelines SET is_default = false WHERE is_default").update();
        jdbc.sql("INSERT INTO sales.pipelines (id, tenant_id, name, is_default, created_by, updated_by) VALUES (:id, platform.current_tenant(), :n, :d, :u, :u)")
            .param("id", id).param("n", in.name().trim()).param("d", makeDefault).param("u", p.userId()).update();
        int pos = 1;
        for (StageIn s : in.stages()) insertStage(id, pos++, s);
        audit.record("pipeline.created", "pipeline", id, null, Map.of("name", in.name()));
        return ResponseEntity.status(201).body(withStages(pipeline(id)));
    }

    @PatchMapping("/{id}")
    @Transactional
    public Map<String, Object> update(@PathVariable UUID id, @Valid @RequestBody PipelinePatch in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("pipeline.write");
        Map<String, Object> cur = pipeline(id);
        if (Boolean.TRUE.equals(in.isDefault())) {
            jdbc.sql("UPDATE sales.pipelines SET is_default = false WHERE is_default AND id <> :id").param("id", id).update();
            jdbc.sql("UPDATE sales.pipelines SET is_default = true, active = true WHERE id = :id").param("id", id).update();
        } else if (Boolean.FALSE.equals(in.isDefault()) && Boolean.TRUE.equals(cur.get("is_default"))) {
            throw ApiException.conflict("DEFAULT_REQUIRED", "Make another pipeline the default instead");
        }
        if (Boolean.FALSE.equals(in.active()) && Boolean.TRUE.equals(cur.get("is_default"))) throw ApiException.conflict("DEFAULT_REQUIRED", "The default pipeline cannot be deactivated");
        jdbc.sql("UPDATE sales.pipelines SET name = COALESCE(CAST(:n AS text), name), active = COALESCE(CAST(:a AS boolean), active), version = version + 1, updated_at = now(), updated_by = :u WHERE id = :id")
            .param("n", in.name() == null ? null : in.name().trim()).param("a", in.active()).param("u", p.userId()).param("id", id).update();
        audit.record("pipeline.updated", "pipeline", id, Map.of("name", String.valueOf(cur.get("name"))), Map.of("name", String.valueOf(in.name()), "active", String.valueOf(in.active())));
        return withStages(pipeline(id));
    }

    /** Appends a stage before the closing (won / lost) stages, or at a given position. */
    @PostMapping("/{id}/stages")
    @Transactional
    public ResponseEntity<Map<String, Object>> addStage(@PathVariable UUID id, @Valid @RequestBody StageIn in) {
        CrmPrincipal.require().need("pipeline.write");
        pipeline(id);
        checkRuleFields(in.requiredFields());
        String type = in.stageType() == null ? "OPEN" : in.stageType();
        int firstClosing = jdbc.sql("SELECT coalesce(min(position), (SELECT coalesce(max(position), 0) + 1 FROM sales.pipeline_stages WHERE pipeline_id = :p)) FROM sales.pipeline_stages WHERE pipeline_id = :p AND stage_type <> 'OPEN'")
            .param("p", id).query(Integer.class).single();
        int pos = "OPEN".equals(type) ? firstClosing : jdbc.sql("SELECT coalesce(max(position), 0) + 1 FROM sales.pipeline_stages WHERE pipeline_id = :p").param("p", id).query(Integer.class).single();
        jdbc.sql("UPDATE sales.pipeline_stages SET position = position + 1 WHERE pipeline_id = :p AND position >= :pos").param("p", id).param("pos", pos).update();
        insertStage(id, pos, in);
        audit.record("pipeline.stage.added", "pipeline", id, Map.of("stage", in.name()));
        return ResponseEntity.status(201).body(withStages(pipeline(id)));
    }

    @PatchMapping("/{id}/stages/{stageId}")
    @Transactional
    public Map<String, Object> updateStage(@PathVariable UUID id, @PathVariable UUID stageId, @Valid @RequestBody StagePatch in) {
        CrmPrincipal.require().need("pipeline.write");
        pipeline(id);
        checkRuleFields(in.requiredFields());
        int n = jdbc.sql("""
            UPDATE sales.pipeline_stages SET name = COALESCE(CAST(:n AS text), name), probability = COALESCE(CAST(:pr AS int), probability),
              expected_days = COALESCE(CAST(:d AS int), expected_days), required_fields = COALESCE(CAST(:rf AS text[]), required_fields)
            WHERE id = :s AND pipeline_id = :p""")
            .param("n", in.name()).param("pr", in.probability()).param("d", in.expectedDays())
            .param("rf", in.requiredFields() == null ? null : in.requiredFields().toArray(new String[0])).param("s", stageId).param("p", id).update();
        if (n == 0) throw ApiException.notFound("Stage");
        audit.record("pipeline.stage.updated", "pipeline", id, Map.of("stageId", stageId.toString()));
        return withStages(pipeline(id));
    }

    // ------------------------------------------------------------------ helpers
    private Map<String, Object> pipeline(UUID id) {
        return jdbc.sql("SELECT * FROM sales.pipelines WHERE id = :id").param("id", id).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.notFound("Pipeline"));
    }
    private Map<String, Object> withStages(Map<String, Object> pipe) {
        Map<String, Object> m = new LinkedHashMap<>(Rows.api(pipe));
        m.remove("tenantId");
        List<Map<String, Object>> stages = Rows.api(jdbc.sql("SELECT * FROM sales.pipeline_stages WHERE pipeline_id = :p ORDER BY position").param("p", pipe.get("id")).query().listOfRows());
        stages.forEach(s -> s.remove("tenantId"));
        m.put("stages", stages);
        return m;
    }
    private void insertStage(UUID pipeline, int pos, StageIn s) {
        checkRuleFields(s.requiredFields());
        String type = s.stageType() == null ? "OPEN" : s.stageType();
        if (!Set.of("OPEN", "WON", "LOST").contains(type)) throw ApiException.invalid("stageType", "must be OPEN, WON or LOST");
        int prob = "WON".equals(type) ? 100 : "LOST".equals(type) ? 0 : s.probability();
        jdbc.sql("""
            INSERT INTO sales.pipeline_stages (tenant_id, pipeline_id, name, position, probability, expected_days, stage_type, required_fields)
            VALUES (platform.current_tenant(), :p, :n, :pos, :pr, :d, :t, CAST(:rf AS text[]))""")
            .param("p", pipeline).param("n", s.name().trim()).param("pos", pos).param("pr", prob).param("d", s.expectedDays()).param("t", type)
            .param("rf", s.requiredFields() == null ? new String[0] : s.requiredFields().toArray(new String[0])).update();
    }
    private static void checkRuleFields(List<String> f) {
        if (f != null) for (String x : f) if (!STAGE_RULE_FIELDS.contains(x)) throw ApiException.invalid("requiredFields", x + " cannot be used as a stage rule; allowed: " + STAGE_RULE_FIELDS);
    }
    private static void validateStages(List<StageIn> stages) {
        boolean won = false, lost = false, closedSeen = false;
        for (StageIn s : stages) {
            String t = s.stageType() == null ? "OPEN" : s.stageType();
            if (t.equals("OPEN") && closedSeen) throw ApiException.invalid("stages", "open stages must come before won / lost stages");
            if (!t.equals("OPEN")) closedSeen = true;
            won |= t.equals("WON"); lost |= t.equals("LOST");
        }
        if (!"OPEN".equals(stages.get(0).stageType() == null ? "OPEN" : stages.get(0).stageType())) throw ApiException.invalid("stages", "the first stage must be open");
        if (!won || !lost) throw ApiException.invalid("stages", "a pipeline needs at least one WON and one LOST stage");
    }
}
