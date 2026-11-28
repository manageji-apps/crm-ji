package com.crmji.sales;

import com.crmji.shared.CrudService;
import com.crmji.shared.EntityRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Workflow actions on leads, opportunities and tasks. CRUD itself is served by the generic resource controller. */
@RestController
@RequestMapping("/api/v1")
public class SalesController {
    public record QualifyRequest(String rating, String note) {}
    public record DisqualifyRequest(String reason) {}
    public record AssignRequest(@NotNull UUID ownerId, String reason) {}
    public record CompleteRequest(String outcome) {}

    private final LeadService leads;
    private final OpportunityService opps;
    private final CrudService crud;
    private final EntityRegistry reg;

    public SalesController(LeadService leads, OpportunityService opps, CrudService crud, EntityRegistry reg) {
        this.leads = leads; this.opps = opps; this.crud = crud; this.reg = reg;
    }

    // ---- leads
    @PostMapping("/leads/{id}/contacted") public Map<String, Object> contacted(@PathVariable UUID id) { return leads.contacted(id); }
    @PostMapping("/leads/{id}/qualify")
    public Map<String, Object> qualify(@PathVariable UUID id, @RequestBody(required = false) QualifyRequest r) {
        return leads.qualify(id, r == null ? null : r.rating(), r == null ? null : r.note());
    }
    @PostMapping("/leads/{id}/disqualify")
    public Map<String, Object> disqualify(@PathVariable UUID id, @RequestBody DisqualifyRequest r) { return leads.disqualify(id, r.reason()); }
    @PostMapping("/leads/{id}/reopen") public Map<String, Object> reopen(@PathVariable UUID id) { return leads.reopen(id); }
    @PostMapping("/leads/{id}/assign")
    public Map<String, Object> assign(@PathVariable UUID id, @Valid @RequestBody AssignRequest r) { return leads.assign(id, r.ownerId(), r.reason()); }
    @PostMapping("/leads/{id}/convert")
    public Map<String, Object> convert(@PathVariable UUID id, @RequestBody(required = false) LeadService.ConvertRequest r) { return leads.convert(id, r); }
    @GetMapping("/leads/{id}/history") public Map<String, Object> leadHistory(@PathVariable UUID id) { return leads.history(id); }
    @GetMapping("/leads/{id}/duplicates") public List<Map<String, Object>> duplicates(@PathVariable UUID id) { return leads.duplicates(id); }

    // ---- opportunities
    @PostMapping("/opportunities/{id}/stage")
    public Map<String, Object> stage(@PathVariable UUID id, @RequestBody OpportunityService.StageChange r) { return opps.changeStage(id, r); }
    @org.springframework.web.bind.annotation.PatchMapping("/opportunities/{id}/stage")
    public Map<String, Object> stagePatch(@PathVariable UUID id, @RequestBody OpportunityService.StageChange r) { return opps.changeStage(id, r); }
    @GetMapping("/opportunities/{id}/history") public List<Map<String, Object>> oppHistory(@PathVariable UUID id) { return opps.history(id); }
    @GetMapping("/opportunities/forecast") public Map<String, Object> forecast() { return opps.forecast(); }

    // ---- tasks / activities
    @PostMapping("/tasks/{id}/complete")
    public Map<String, Object> completeTask(@PathVariable UUID id, @RequestBody(required = false) CompleteRequest r) { return complete("tasks", id, r); }
    @PostMapping("/activities/{id}/complete")
    public Map<String, Object> completeActivity(@PathVariable UUID id, @RequestBody(required = false) CompleteRequest r) { return complete("activities", id, r); }

    private Map<String, Object> complete(String resource, UUID id, CompleteRequest r) {
        var def = reg.require(resource);
        Map<String, Object> existing = crud.load(def, id, false);
        if ("COMPLETED".equals(existing.get("status"))) return crud.get(def, id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", existing.get("version")); body.put("status", "COMPLETED");
        if (r != null && r.outcome() != null) body.put("outcome", r.outcome());
        return crud.update(def, id, body);
    }
}
