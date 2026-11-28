package com.crmji.marketing;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Marketing API (SRS 5.9, 7). Campaigns, costs, templates, segments and forms are generic resources; this controller adds the workflow actions. */
@RestController
@RequestMapping("/api/v1")
public class MarketingController {
    private final MarketingService svc;
    public MarketingController(MarketingService svc) { this.svc = svc; }

    @GetMapping("/campaigns/{id}/members") public Map<String, Object> members(@PathVariable UUID id, @RequestParam Map<String, String> q) { return svc.members(id, q); }
    @PostMapping("/campaigns/{id}/members") public Map<String, Object> add(@PathVariable UUID id, @RequestBody MarketingService.MembersIn in) { return svc.addMembers(id, in); }
    @PostMapping("/campaigns/{id}/members/from-segment") public Map<String, Object> fromSegment(@PathVariable UUID id) { return svc.addFromSegment(id); }
    @DeleteMapping("/campaigns/{id}/members/{memberId}")
    public ResponseEntity<Void> remove(@PathVariable UUID id, @PathVariable UUID memberId) { svc.removeMember(id, memberId); return ResponseEntity.noContent().build(); }
    @PostMapping("/campaigns/{id}/members/{memberId}/respond") public Map<String, Object> respond(@PathVariable UUID id, @PathVariable UUID memberId) { return svc.respond(id, memberId); }
    @PostMapping("/campaigns/{id}/send") public Map<String, Object> send(@PathVariable UUID id) { return svc.send(id); }
    @GetMapping("/campaigns/{id}/events") public Map<String, Object> events(@PathVariable UUID id, @RequestParam Map<String, String> q) { return svc.events(id, q); }
    @GetMapping("/campaigns/{id}/performance") public Map<String, Object> performance(@PathVariable UUID id) { return svc.performance(id); }
    @GetMapping("/segments/{id}/preview") public Map<String, Object> preview(@PathVariable UUID id) { return svc.previewSegment(id); }
    @GetMapping("/marketing/mail-status") public Map<String, Object> mailStatus() { com.crmji.security.CrmPrincipal.require().need("campaign.read"); return svc.mailStatus(); }
    @GetMapping("/analytics/dashboards/marketing") public Map<String, Object> dashboard() { return svc.dashboard(); }

    // ---- anonymous endpoints (permitted in SecurityConfig); the tenant is found from an unguessable key, never from the request
    @GetMapping("/public/forms/{key}") public Map<String, Object> formInfo(@PathVariable String key) { return svc.formInfo(key); }
    @PostMapping("/public/forms/{key}/submissions")
    public ResponseEntity<Map<String, Object>> submit(@PathVariable String key, @RequestBody MarketingService.FormIn in, HttpServletRequest req) {
        return ResponseEntity.status(201).body(svc.submitForm(key, in, req.getRemoteAddr()));
    }
    @PostMapping("/public/unsubscribe/{token}")
    public ResponseEntity<Map<String, Object>> unsubscribePost(@PathVariable String token) {
        return svc.unsubscribe(token) ? ResponseEntity.ok(Map.of("unsubscribed", true)) : ResponseEntity.status(404).body(Map.of("code", "NOT_FOUND", "message", "Link not recognised"));
    }
    /** The link in the e-mail: one click opts the recipient out and shows a plain confirmation page (no user data in it). */
    @GetMapping(value = "/public/unsubscribe/{token}", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<byte[]> unsubscribePage(@PathVariable String token) {
        boolean ok = svc.unsubscribe(token);
        String html = "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>Unsubscribe</title></head>"
            + "<body style=\"font-family:sans-serif;max-width:32rem;margin:4rem auto;padding:0 1rem\"><h1>" + (ok ? "You are unsubscribed" : "Link not recognised") + "</h1><p>"
            + (ok ? "We will not send you marketing e-mail again." : "This unsubscribe link is not valid.") + "</p></body></html>";
        return ResponseEntity.status(ok ? 200 : 404).contentType(MediaType.TEXT_HTML).body(html.getBytes(StandardCharsets.UTF_8));
    }
}
