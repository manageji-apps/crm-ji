package com.crmji.portal;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Customer portal API (/portal/**, customer sign-in only) and the staff endpoints that manage portal users (/portal-users). */
@RestController
@RequestMapping("/api/v1")
public class PortalController {
    public record Body(String body) {}
    private final PortalService svc;
    public PortalController(PortalService svc) { this.svc = svc; }

    // ---- staff
    @GetMapping("/portal-users") public List<Map<String, Object>> users() { return svc.users(); }
    @PostMapping("/portal-users/invite") public ResponseEntity<Map<String, Object>> invite(@RequestBody PortalService.Invite in) { return ResponseEntity.status(201).body(svc.invite(in.contactId())); }
    @PostMapping("/portal-users/{id}/deactivate") public Map<String, Object> deactivate(@PathVariable UUID id) { return svc.deactivate(id); }

    // ---- customer
    @GetMapping("/portal/me") public Map<String, Object> me() { return svc.profile(); }
    @GetMapping("/portal/tickets") public List<Map<String, Object>> tickets() { return svc.tickets(); }
    @PostMapping("/portal/tickets") public ResponseEntity<Map<String, Object>> createTicket(@RequestBody PortalService.TicketIn in) { return ResponseEntity.status(201).body(svc.createTicket(in)); }
    @GetMapping("/portal/tickets/{id}") public Map<String, Object> ticket(@PathVariable UUID id) { return svc.ticket(id); }
    @PostMapping("/portal/tickets/{id}/comments") public Map<String, Object> reply(@PathVariable UUID id, @RequestBody Body in) { return svc.reply(id, in.body()); }
    @PostMapping("/portal/tickets/{id}/feedback") public Map<String, Object> feedback(@PathVariable UUID id, @RequestBody PortalService.Feedback in) { return svc.feedback(id, in); }

    @GetMapping("/portal/quotations") public List<Map<String, Object>> quotations() { return svc.quotations(); }
    @GetMapping("/portal/quotations/{id}") public Map<String, Object> quotation(@PathVariable UUID id) { return svc.quotation(id); }
    @PostMapping("/portal/quotations/{id}/accept") public Map<String, Object> accept(@PathVariable UUID id, @RequestBody PortalService.SignIn in) { return svc.decideQuotation(id, true, in); }
    @PostMapping("/portal/quotations/{id}/decline") public Map<String, Object> decline(@PathVariable UUID id, @RequestBody PortalService.SignIn in) { return svc.decideQuotation(id, false, in); }
    @GetMapping("/portal/quotations/{id}/pdf") public ResponseEntity<byte[]> quotationPdf(@PathVariable UUID id) { return pdf(svc.quotationPdf(id), "quotation"); }

    @GetMapping("/portal/contracts") public List<Map<String, Object>> contracts() { return svc.contracts(); }
    @GetMapping("/portal/contracts/{id}") public Map<String, Object> contract(@PathVariable UUID id) { return svc.contract(id); }
    @PostMapping("/portal/contracts/{id}/sign") public Map<String, Object> sign(@PathVariable UUID id, @RequestBody PortalService.SignIn in) { return svc.signContract(id, in); }
    @GetMapping("/portal/contracts/{id}/pdf") public ResponseEntity<byte[]> contractPdf(@PathVariable UUID id) { Object[] r = svc.contractPdf(id); return pdf((byte[]) r[0], "contract-" + r[1]); }

    @GetMapping("/portal/orders") public List<Map<String, Object>> orders() { return svc.orders(); }
    @GetMapping("/portal/orders/{id}/pdf") public ResponseEntity<byte[]> orderPdf(@PathVariable UUID id) { Object[] r = svc.orderPdf(id); return pdf((byte[]) r[0], "order-" + r[1]); }

    private static ResponseEntity<byte[]> pdf(byte[] bytes, String name) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name.replaceAll("[^A-Za-z0-9._-]", "_") + ".pdf\"")
            .header("X-Content-Type-Options", "nosniff").body(bytes);
    }
}
