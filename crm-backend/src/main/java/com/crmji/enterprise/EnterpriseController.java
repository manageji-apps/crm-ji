package com.crmji.enterprise;

import com.crmji.security.CrmPrincipal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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

/** Workflow endpoints of the enterprise modules. Plain create / read / update / delete of the same resources is served by the generic resource controller. */
@RestController
@RequestMapping("/api/v1")
public class EnterpriseController {
    public record Reason(String reason) {}
    public record Status(String status) {}
    public record Decision(Integer protectDays, String reason) {}
    public record Fulfil(String deliveryStatus) {}
    public record Member(UUID userId) {}
    public record Emoji(String emoji) {}
    public record Body(String body) {}
    public record RecordRef(UUID recordId) {}
    public record SearchIn(String query, Boolean pinned) {}

    private final EnterpriseService svc;
    private final ChatService chat;
    private final AutomationService automation;
    private final ReportService reports;
    private final TemplateService templates;
    private final InsightService insight;
    private final org.springframework.jdbc.core.simple.JdbcClient jdbc;

    public EnterpriseController(EnterpriseService svc, ChatService chat, AutomationService automation, ReportService reports, TemplateService templates, InsightService insight,
                                org.springframework.jdbc.core.simple.JdbcClient jdbc) {
        this.svc = svc; this.chat = chat; this.automation = automation; this.reports = reports; this.templates = templates; this.insight = insight; this.jdbc = jdbc;
    }

    // ---- orders
    @PostMapping("/sales-orders/from-quotation/{id}") public ResponseEntity<Map<String, Object>> fromQuote(@PathVariable UUID id) { return ResponseEntity.status(201).body(svc.orderFromQuotation(id)); }
    @PostMapping("/sales-orders/{id}/confirm") public Map<String, Object> confirm(@PathVariable UUID id) { return svc.confirmOrder(id); }
    @PostMapping("/sales-orders/{id}/cancel") public Map<String, Object> cancel(@PathVariable UUID id, @RequestBody(required = false) Reason r) { return svc.cancelOrder(id, r == null ? null : r.reason()); }
    @PostMapping("/sales-orders/{id}/fulfil") public Map<String, Object> fulfil(@PathVariable UUID id, @RequestBody(required = false) Fulfil f) { return svc.fulfilOrder(id, f == null ? null : f.deliveryStatus()); }

    // ---- contracts
    @PostMapping("/contracts/{id}/{step:submit|approve|reject|sign|activate|terminate}")
    public Map<String, Object> contractStep(@PathVariable UUID id, @PathVariable String step, @RequestBody(required = false) Map<String, Object> in) { return svc.contractStep(id, step, in == null ? Map.of() : in); }
    @PostMapping("/contracts/{id}/renew") public ResponseEntity<Map<String, Object>> renew(@PathVariable UUID id) { return ResponseEntity.status(201).body(svc.renewContract(id)); }
    @GetMapping("/contracts/expiring")
    public Map<String, Object> expiring(@RequestParam(defaultValue = "60") int days) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("contract.read");
        int d = Math.min(365, Math.max(1, days));
        return Map.of("days", d, "items", com.crmji.shared.Rows.api(jdbc.sql("""
            SELECT c.id, c.number, c.title, c.end_date, c.value, c.currency, c.status, (SELECT a.name FROM sales.accounts a WHERE a.id = c.account_id) AS account_name
            FROM sales.contracts c WHERE c.status IN ('SIGNED','ACTIVE') AND c.end_date BETWEEN current_date AND current_date + :d AND (CAST(:all AS boolean) OR c.owner_id = :me)
            ORDER BY c.end_date LIMIT 200""").param("d", d).param("all", p.has("contract.all")).param("me", p.userId()).query().listOfRows()));
    }

    // ---- subscriptions, partners, visits
    @PostMapping("/subscriptions/{id}/cancel") public Map<String, Object> cancelSub(@PathVariable UUID id, @RequestBody Reason r) { return svc.cancelSubscription(id, r.reason()); }
    @GetMapping("/subscriptions/metrics") public Map<String, Object> metrics() { return svc.subscriptionMetrics(); }
    @PostMapping("/partners/{id}/status") public Map<String, Object> partnerStatus(@PathVariable UUID id, @RequestBody Status s) { return svc.partnerStatus(id, s.status()); }
    @PostMapping("/deal-registrations/{id}/approve") public Map<String, Object> approveDeal(@PathVariable UUID id, @RequestBody(required = false) Decision d) { return svc.decideDeal(id, true, d == null ? null : d.protectDays(), null); }
    @PostMapping("/deal-registrations/{id}/reject") public Map<String, Object> rejectDeal(@PathVariable UUID id, @RequestBody Decision d) { return svc.decideDeal(id, false, null, d.reason()); }
    @PostMapping("/visits/{id}/check-in") public Map<String, Object> checkIn(@PathVariable UUID id, @RequestBody Map<String, Object> in) { return svc.visitCheckIn(id, in); }
    @PostMapping("/visits/{id}/check-out") public Map<String, Object> checkOut(@PathVariable UUID id, @RequestBody(required = false) Map<String, Object> in) { return svc.visitCheckOut(id, in == null ? Map.of() : in); }
    @PostMapping("/visits/{id}/verify") public Map<String, Object> verify(@PathVariable UUID id) { return svc.visitVerify(id); }

    // ---- calendar, dashboard, saved searches
    @GetMapping("/calendar") public List<Map<String, Object>> calendar(@RequestParam String from, @RequestParam String to) { return insight.calendar(from, to); }
    @GetMapping("/analytics/dashboards/executive") public Map<String, Object> executive() { return insight.executive(); }
    @GetMapping("/saved-searches") public List<Map<String, Object>> searches() { return insight.savedSearches(); }
    @PostMapping("/saved-searches") public ResponseEntity<Map<String, Object>> saveSearch(@RequestBody SearchIn in) { return ResponseEntity.status(201).body(insight.saveSearch(in.query(), Boolean.TRUE.equals(in.pinned()))); }
    @DeleteMapping("/saved-searches/{id}") public ResponseEntity<Void> deleteSearch(@PathVariable UUID id) { insight.deleteSearch(id); return ResponseEntity.noContent().build(); }

    // ---- chat and notifications
    @GetMapping("/conversations") public List<Map<String, Object>> conversations(@RequestParam(required = false) String kind) { return chat.list(kind); }
    @PostMapping("/conversations") public ResponseEntity<Map<String, Object>> open(@RequestBody ChatService.ConversationIn in) { return ResponseEntity.status(201).body(chat.open(in)); }
    @GetMapping("/conversations/{id}") public Map<String, Object> conversation(@PathVariable UUID id) { return chat.get(id); }
    @PostMapping("/conversations/{id}/members") public Map<String, Object> addMember(@PathVariable UUID id, @RequestBody Member m) { return chat.addMember(id, m.userId()); }
    @PostMapping("/conversations/{id}/archive") public ResponseEntity<Void> archive(@PathVariable UUID id) { chat.archive(id); return ResponseEntity.noContent().build(); }
    @PostMapping("/conversations/{id}/read") public ResponseEntity<Void> read(@PathVariable UUID id) { chat.markRead(id); return ResponseEntity.noContent().build(); }
    @GetMapping("/conversations/{id}/messages")
    public Map<String, Object> messages(@PathVariable UUID id, @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) { return chat.messages(id, page, size); }
    @PostMapping("/conversations/{id}/messages") public ResponseEntity<Map<String, Object>> post(@PathVariable UUID id, @RequestBody ChatService.MessageIn in) { return ResponseEntity.status(201).body(chat.post(id, in)); }
    @PatchMapping("/messages/{id}") public Map<String, Object> edit(@PathVariable UUID id, @RequestBody Body b) { return chat.edit(id, b.body()); }
    @DeleteMapping("/messages/{id}") public ResponseEntity<Void> deleteMessage(@PathVariable UUID id) { chat.delete(id); return ResponseEntity.noContent().build(); }
    @PostMapping("/messages/{id}/reactions") public Map<String, Object> react(@PathVariable UUID id, @RequestBody Emoji e) { return chat.react(id, e.emoji()); }
    @PostMapping("/messages/{id}/pin") public Map<String, Object> pin(@PathVariable UUID id) { return chat.pin(id, true); }
    @PostMapping("/messages/{id}/unpin") public Map<String, Object> unpin(@PathVariable UUID id) { return chat.pin(id, false); }
    @GetMapping("/chat/search") public List<Map<String, Object>> chatSearch(@RequestParam String q) { return chat.search(q); }
    @GetMapping("/notifications")
    public Map<String, Object> notifications(@RequestParam(defaultValue = "false") boolean unread, @RequestParam(defaultValue = "30") int size) { return chat.notifications(unread, size); }
    @PostMapping("/notifications/{id}/read") public ResponseEntity<Void> readNotification(@PathVariable UUID id) { chat.readNotification(id); return ResponseEntity.noContent().build(); }
    @PostMapping("/notifications/read-all") public Map<String, Object> readAll() { return Map.of("marked", chat.readAllNotifications()); }

    // ---- automation, reports, templates
    @PostMapping("/automation-rules/{id}/dry-run")
    public Map<String, Object> dryRun(@PathVariable UUID id, @RequestBody RecordRef r) { CrmPrincipal.require().need("automation.write"); return automation.dryRun(id, r.recordId()); }
    @GetMapping("/automation-rules/{id}/runs")
    public List<Map<String, Object>> runs(@PathVariable UUID id) {
        CrmPrincipal.require().need("automation.read");
        return com.crmji.shared.Rows.api(jdbc.sql("SELECT id, event_id, status, detail, duration_ms, created_at FROM automation.rule_runs WHERE rule_id = :r ORDER BY created_at DESC LIMIT 100").param("r", id).query().listOfRows());
    }
    @PostMapping("/reports/run") public Map<String, Object> runReport(@RequestBody ReportService.Definition d) { return reports.run(d); }
    @PostMapping("/reports/export")
    public ResponseEntity<String> exportReport(@RequestBody ReportService.Definition d) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"report-" + d.module() + ".csv\"").contentType(MediaType.parseMediaType("text/csv")).body(reports.csv(d));
    }
    @GetMapping("/saved-reports/{id}/run") public Map<String, Object> runSaved(@PathVariable UUID id) { return reports.runSaved(id); }
    @PostMapping("/document-templates/{id}/render") public Map<String, Object> render(@PathVariable UUID id, @RequestBody(required = false) RecordRef r) { return templates.render(id, r == null ? null : r.recordId()); }
}
