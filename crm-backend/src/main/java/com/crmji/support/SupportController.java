package com.crmji.support;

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

/** Helpdesk API (SRS 7: GET/POST /tickets, POST /tickets/{id}/assign, POST /tickets/{id}/resolve). Categories, queues and SLA policies use the generic resource controller. */
@RestController
@RequestMapping("/api/v1")
public class SupportController {
    private final TicketService tickets;
    public SupportController(TicketService tickets) { this.tickets = tickets; }

    @GetMapping("/tickets") public Map<String, Object> list(@RequestParam Map<String, String> q) { return tickets.list(q); }
    @GetMapping("/tickets/{id}") public Map<String, Object> get(@PathVariable UUID id) { return tickets.get(id); }
    @PostMapping("/tickets")
    public ResponseEntity<Map<String, Object>> create(@RequestBody TicketService.TicketIn in) { return ResponseEntity.status(201).body(tickets.create(in)); }
    @PatchMapping("/tickets/{id}") public Map<String, Object> update(@PathVariable UUID id, @RequestBody TicketService.TicketIn in) { return tickets.update(id, in); }
    @DeleteMapping("/tickets/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) { tickets.delete(id); return ResponseEntity.noContent().build(); }

    @PostMapping("/tickets/{id}/assign") public Map<String, Object> assign(@PathVariable UUID id, @RequestBody TicketService.AssignIn in) { return tickets.assign(id, in); }
    @PostMapping("/tickets/{id}/status") public Map<String, Object> status(@PathVariable UUID id, @RequestBody TicketService.StatusIn in) { return tickets.changeStatus(id, in); }
    @PostMapping("/tickets/{id}/resolve") public Map<String, Object> resolve(@PathVariable UUID id, @RequestBody TicketService.ResolveIn in) { return tickets.resolve(id, in); }
    @PostMapping("/tickets/{id}/comments") public Map<String, Object> comment(@PathVariable UUID id, @RequestBody TicketService.CommentIn in) { return tickets.comment(id, in); }
    @PostMapping("/tickets/{id}/feedback") public Map<String, Object> feedback(@PathVariable UUID id, @RequestBody TicketService.FeedbackIn in) { return tickets.feedback(id, in); }

    @GetMapping("/analytics/dashboards/support") public Map<String, Object> dashboard() { return tickets.dashboard(); }
}
