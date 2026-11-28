package com.crmji.quotes;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Quotations, their approval workflow and the approver inbox. Products and price books use the generic resource controller. */
@RestController
@RequestMapping("/api/v1")
public class QuotationController {
    public record VersionOnly(Integer version) {}

    private final QuotationService quotes;
    private final ApprovalRuleService rules;
    public QuotationController(QuotationService quotes, ApprovalRuleService rules) { this.quotes = quotes; this.rules = rules; }

    @GetMapping("/quotations") public Map<String, Object> list(@RequestParam Map<String, String> q) { return quotes.list(q); }
    @GetMapping("/quotations/{id}") public Map<String, Object> get(@PathVariable UUID id) { return quotes.get(id); }
    @PostMapping("/quotations")
    public ResponseEntity<Map<String, Object>> create(@RequestBody QuotationService.QuoteIn in) { return ResponseEntity.status(201).body(quotes.create(in)); }
    @PutMapping("/quotations/{id}") public Map<String, Object> update(@PathVariable UUID id, @RequestBody QuotationService.QuoteIn in) { return quotes.update(id, in); }
    @DeleteMapping("/quotations/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) { quotes.delete(id); return ResponseEntity.noContent().build(); }

    @GetMapping("/quotations/{id}/approval-path") public Map<String, Object> path(@PathVariable UUID id) { return quotes.approvalPath(id); }
    @PostMapping("/quotations/{id}/submit")
    public Map<String, Object> submit(@PathVariable UUID id, @RequestBody VersionOnly r) { return quotes.submit(id, r.version()); }
    @PostMapping("/quotations/{id}/approve")
    public Map<String, Object> approve(@PathVariable UUID id, @RequestBody(required = false) QuotationService.Decision d) { return quotes.approve(id, d); }
    @PostMapping("/quotations/{id}/reject")
    public Map<String, Object> reject(@PathVariable UUID id, @RequestBody(required = false) QuotationService.Decision d) { return quotes.reject(id, d); }
    @PostMapping("/quotations/{id}/recall") public Map<String, Object> recall(@PathVariable UUID id) { return quotes.recall(id); }
    @PostMapping("/quotations/{id}/revise") public Map<String, Object> revise(@PathVariable UUID id) { return quotes.revise(id); }
    @PostMapping("/quotations/{id}/send") public Map<String, Object> send(@PathVariable UUID id) { return quotes.send(id); }
    @PostMapping("/quotations/{id}/accept") public Map<String, Object> accept(@PathVariable UUID id) { return quotes.accept(id); }
    @PostMapping("/quotations/{id}/decline")
    public Map<String, Object> decline(@PathVariable UUID id, @RequestBody QuotationService.Reason r) { return quotes.decline(id, r.reason()); }

    @GetMapping("/approvals/inbox") public List<Map<String, Object>> inbox() { return quotes.inbox(); }

    // ---- approval rules (tenant configuration)
    @GetMapping("/approval-rules") public List<Map<String, Object>> rules() { return rules.list(); }
    @PostMapping("/approval-rules")
    public ResponseEntity<Map<String, Object>> createRule(@RequestBody ApprovalRuleService.RuleIn in) { return ResponseEntity.status(201).body(rules.create(in)); }
    @PutMapping("/approval-rules/{id}") public Map<String, Object> updateRule(@PathVariable UUID id, @RequestBody ApprovalRuleService.RuleIn in) { return rules.update(id, in); }
    @DeleteMapping("/approval-rules/{id}")
    public ResponseEntity<Void> deleteRule(@PathVariable UUID id) { rules.delete(id); return ResponseEntity.noContent().build(); }
}
