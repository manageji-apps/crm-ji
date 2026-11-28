package com.crmji.integration;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Management of API keys and webhooks. Requires integration.manage and a user session (API keys cannot reach these paths). */
@RestController
@RequestMapping("/api/v1/integration")
public class IntegrationController {
    private final IntegrationService svc;
    public IntegrationController(IntegrationService svc) { this.svc = svc; }

    @GetMapping("/api-keys") public List<Map<String, Object>> keys() { return svc.listKeys(); }
    @PostMapping("/api-keys") public ResponseEntity<Map<String, Object>> createKey(@RequestBody IntegrationService.KeyIn in) { return ResponseEntity.status(201).body(svc.createKey(in)); }
    @DeleteMapping("/api-keys/{id}") public ResponseEntity<Void> revoke(@PathVariable UUID id) { svc.revokeKey(id); return ResponseEntity.noContent().build(); }

    @GetMapping("/webhooks") public List<Map<String, Object>> hooks() { return svc.listHooks(); }
    @PostMapping("/webhooks") public ResponseEntity<Map<String, Object>> createHook(@RequestBody IntegrationService.HookIn in) { return ResponseEntity.status(201).body(svc.createHook(in)); }
    @PatchMapping("/webhooks/{id}") public Map<String, Object> update(@PathVariable UUID id, @RequestBody IntegrationService.HookIn in) { return svc.updateHook(id, in); }
    @DeleteMapping("/webhooks/{id}") public ResponseEntity<Void> delete(@PathVariable UUID id) { svc.deleteHook(id); return ResponseEntity.noContent().build(); }
    @PostMapping("/webhooks/{id}/ping") public Map<String, Object> ping(@PathVariable UUID id) { return svc.ping(id); }
    @GetMapping("/webhooks/{id}/deliveries") public List<Map<String, Object>> deliveries(@PathVariable UUID id, @RequestParam(required = false) String status) { return svc.deliveries(id, status); }
    @PostMapping("/deliveries/{id}/redeliver") public Map<String, Object> redeliver(@PathVariable UUID id) { return svc.redeliver(id); }
}
