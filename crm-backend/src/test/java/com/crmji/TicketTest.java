package com.crmji;

import com.crmji.integration.OutboxDispatcher;
import com.crmji.support.BusinessCalendar;
import com.crmji.support.SlaMonitor;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

import static org.assertj.core.api.Assertions.assertThat;

/** Helpdesk: tickets, SLA clock with business hours and pauses, escalation monitor, access scoping. */
class TicketTest extends ApiTestBase {
    @Autowired SlaMonitor monitor;
    @Autowired OutboxDispatcher dispatcher;
    private final BusinessCalendar hours = BusinessCalendar.of("Asia/Kolkata", "09:00", "18:00", "1,2,3,4,5");

    private Resp ticket(Session s, String priority) throws Exception {
        return post("/api/v1/tickets", s, Map.of("subject", "Printer broken " + uniq(), "priority", priority, "requesterName", "Customer " + uniq(), "channel", "PHONE"));
    }
    private UUID ticketId(Session s, String priority) throws Exception {
        Resp r = ticket(s, priority);
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return r.id();
    }
    private Session manualTenant(Session admin) throws Exception {
        assertThat(send(HttpMethod.PUT, "/api/v1/settings", admin, Map.of("support.assignment.mode", "MANUAL")).status()).isEqualTo(200);
        return admin;
    }
    private Instant at(Resp r, String field) { return Instant.parse(r.body().path(field).asText()); }
    /** Timestamps are serialised to the millisecond, the database keeps microseconds: compare within a few milliseconds. */
    private void near(Instant actual, Instant expected) { assertThat(actual.toEpochMilli()).isCloseTo(expected.toEpochMilli(), org.assertj.core.api.Assertions.within(5L)); }
    private Instant sla(Resp r, String clock) { return Instant.parse(r.body().path("sla").path(clock).path("dueAt").asText()); }

    @Test
    void ticketGetsItsSlaFromThePolicyAndTheTenantsSupportHours() throws Exception {
        Session admin = register("Sla Org " + uniq());
        Resp urgent = ticket(admin, "URGENT");
        assertThat(urgent.status()).as(urgent.body().toString()).isEqualTo(201);
        assertThat(urgent.text("number")).matches("T-\\d{4}-\\d{5}");
        assertThat(urgent.text("status")).isEqualTo("NEW");
        Instant created = at(urgent, "createdAt");
        near(sla(urgent, "response"), created.plus(Duration.ofMinutes(15)));
        near(sla(urgent, "resolution"), created.plus(Duration.ofMinutes(240)));

        Resp normal = ticket(admin, "NORMAL");
        Instant c2 = at(normal, "createdAt");
        near(sla(normal, "response"), hours.plusWorkingMinutes(c2, 240));
        near(sla(normal, "resolution"), hours.plusWorkingMinutes(c2, 1440));
        assertThat(normal.body().path("sla").path("response").path("state").asText()).isEqualTo("OK");

        // priority change recomputes the clock from the creation time, and is audited
        Resp changed = send(HttpMethod.PATCH, "/api/v1/tickets/" + normal.id(), admin, Map.of("priority", "URGENT", "version", normal.body().path("version").asInt()));
        assertThat(changed.status()).as(changed.body().toString()).isEqualTo(200);
        near(sla(changed, "response"), c2.plus(Duration.ofMinutes(15)));
        assertThat(auditCount(admin.tenantId(), "ticket.priority.changed")).isEqualTo(1);
    }

    @Test
    void invalidTicketsAreRejected() throws Exception {
        Session admin = register("Invalid Tickets " + uniq());
        Session other = register("Other Tickets " + uniq());
        assertThat(post("/api/v1/tickets", admin, Map.of("subject", "x")).status()).as("who raised it?").isEqualTo(422);
        assertThat(post("/api/v1/tickets", admin, Map.of("requesterName", "A")).status()).as("subject").isEqualTo(422);
        assertThat(post("/api/v1/tickets", admin, Map.of("subject", "x", "requesterName", "A", "priority", "SOON")).status()).isEqualTo(422);
        assertThat(post("/api/v1/tickets", admin, Map.of("subject", "x", "requesterName", "A", "channel", "FAX")).status()).isEqualTo(422);
        assertThat(post("/api/v1/tickets", admin, Map.of("subject", "x", "requesterEmail", "nope")).status()).isEqualTo(422);
        assertThat(post("/api/v1/tickets", admin, Map.of("subject", "x".repeat(301), "requesterName", "A")).status()).isEqualTo(422);
        UUID foreignCategory = UUID.fromString(get("/api/v1/ticket-categories", other).body().path("items").get(0).path("id").asText());
        assertThat(post("/api/v1/tickets", admin, Map.of("subject", "x", "requesterName", "A", "categoryId", foreignCategory.toString())).status()).as("another tenant's category").isEqualTo(422);
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        assertThat(post("/api/v1/tickets", exec, Map.of("subject", "x", "requesterName", "A")).status()).as("sellers can read tickets, not create").isEqualTo(403);
    }

    @Test
    void newTicketsAreAssignedToTheLeastLoadedAgentWhenTheTenantUsesAutoAssignment() throws Exception {
        Session admin = register("Auto Assign " + uniq());
        Session agent = addUser(admin, "Agent One", "SUPPORT_AGENT");
        UUID t1 = ticketId(agent, "NORMAL"), t2 = ticketId(agent, "NORMAL");
        for (int i = 0; i < 40; i++) { owner.update("UPDATE integration.outbox_events SET next_attempt_at = now() WHERE status = 'PENDING'"); dispatcher.dispatchOnce(); }
        Resp a = get("/api/v1/tickets/" + t1, agent), b = get("/api/v1/tickets/" + t2, agent);
        assertThat(a.text("status")).as("assignment opens the ticket").isEqualTo("OPEN");
        assertThat(a.body().path("assigneeId").isNull()).isFalse();
        assertThat(a.text("assigneeId")).as("load is balanced between the two people who can work tickets").isNotEqualTo(b.text("assigneeId"));
        assertThat(auditCount(admin.tenantId(), "ticket.assigned")).isEqualTo(2);
        // redelivery of the same events does not assign twice
        long before = owner.queryForObject("SELECT count(*) FROM support.ticket_assignments WHERE tenant_id = ?", Long.class, admin.tenantId());
        owner.update("UPDATE integration.outbox_events SET status = 'PENDING', next_attempt_at = now() WHERE tenant_id = ? AND event_type = 'ticket.created'", admin.tenantId());
        dispatcher.dispatchOnce();
        assertThat(owner.queryForObject("SELECT count(*) FROM support.ticket_assignments WHERE tenant_id = ?", Long.class, admin.tenantId())).isEqualTo(before);
    }

    @Test
    void agentsSeeAndTouchOnlyTheirOwnTicketsButCanTakeUnassignedOnes() throws Exception {
        Session admin = manualTenant(register("Scope Tickets " + uniq()));
        Session a = addUser(admin, "Agent A", "SUPPORT_AGENT"), b = addUser(admin, "Agent B", "SUPPORT_AGENT");
        Session mgr = addUser(admin, "Support Boss", "SUPPORT_MANAGER");
        Session other = register("Elsewhere " + uniq());
        UUID id = ticketId(a, "NORMAL");
        assertThat(get("/api/v1/tickets/" + id, b).status()).as("unassigned tickets are visible to every agent").isEqualTo(200);
        // B takes it
        Resp take = post("/api/v1/tickets/" + id + "/assign", b, Map.of("assigneeId", b.userId().toString()));
        assertThat(take.status()).as(take.body().toString()).isEqualTo(200);
        assertThat(take.text("status")).isEqualTo("OPEN");
        assertThat(post("/api/v1/tickets/" + id + "/assign", a, Map.of("assigneeId", a.userId().toString())).status()).as("already taken: only managers reassign").isEqualTo(403);
        // A created it but it is now B's: A can still read it, cannot work it
        assertThat(get("/api/v1/tickets/" + id, a).status()).isEqualTo(200);
        assertThat(post("/api/v1/tickets/" + id + "/comments", a, Map.of("body", "hello")).status()).isEqualTo(403);
        assertThat(post("/api/v1/tickets/" + id + "/resolve", a, Map.of("resolution", "x")).status()).isEqualTo(403);
        // agents cannot hand tickets to other people; the manager can, but only to someone who can work tickets
        assertThat(post("/api/v1/tickets/" + id + "/assign", b, Map.of("assigneeId", a.userId().toString())).status()).isEqualTo(403);
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        assertThat(post("/api/v1/tickets/" + id + "/assign", mgr, Map.of("assigneeId", exec.userId().toString())).status()).as("seller cannot work tickets").isEqualTo(422);
        Resp re = post("/api/v1/tickets/" + id + "/assign", mgr, Map.of("assigneeId", a.userId().toString(), "reason", "Specialist"));
        assertThat(re.status()).isEqualTo(200);
        assertThat(re.text("assigneeId")).isEqualTo(a.userId().toString());
        // another tenant
        assertThat(get("/api/v1/tickets/" + id, other).status()).isEqualTo(404);
        assertThat(post("/api/v1/tickets/" + id + "/comments", other, Map.of("body", "x")).status()).isEqualTo(404);
        // list scoping: B no longer sees A's assigned ticket in "mine", the manager sees everything
        assertThat(get("/api/v1/tickets?mine=true", b).body().path("total").asInt()).isZero();
        assertThat(get("/api/v1/tickets", mgr).body().path("total").asInt()).isEqualTo(1);
        // the owner row-level security still holds with no tenant context
        Long visible = new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
            "jdbc:postgresql://localhost:5432/crm_test", "crm_app", "CrmApp@123")).queryForObject("SELECT count(*) FROM support.tickets", Long.class);
        assertThat(visible).isZero();
    }

    @Test
    void commentsInternalNotesAndTheFirstResponse() throws Exception {
        Session admin = manualTenant(register("Comments " + uniq()));
        Session agent = addUser(admin, "Agent", "SUPPORT_AGENT");
        UUID id = ticketId(agent, "NORMAL");
        assertThat(post("/api/v1/tickets/" + id + "/comments", agent, Map.of("body", "")).status()).isEqualTo(422);
        assertThat(post("/api/v1/tickets/" + id + "/comments", agent, Map.of("body", "x", "internal", true, "fromCustomer", true)).status()).isEqualTo(422);
        Resp note = post("/api/v1/tickets/" + id + "/comments", agent, Map.of("body", "Looks like a driver issue", "internal", true));
        assertThat(note.status()).isEqualTo(200);
        assertThat(note.body().path("firstResponseAt").isNull()).as("an internal note is not a response").isTrue();
        assertThat(note.body().path("sla").path("response").path("state").asText()).isEqualTo("OK");
        Resp reply = post("/api/v1/tickets/" + id + "/comments", agent, Map.of("body", "We are looking into it"));
        assertThat(reply.body().path("firstResponseAt").isNull()).isFalse();
        assertThat(reply.text("status")).isEqualTo("OPEN");
        assertThat(reply.body().path("sla").path("response").path("state").asText()).isEqualTo("MET");
        assertThat(reply.body().path("comments").size()).isEqualTo(2);
        assertThat(reply.body().path("comments").get(0).path("internal").asBoolean()).isTrue();
        Instant first = at(reply, "firstResponseAt");
        assertThat(at(post("/api/v1/tickets/" + id + "/comments", agent, Map.of("body", "second reply")), "firstResponseAt")).as("only the first reply counts").isEqualTo(first);
    }

    @Test
    void pausingTheSlaClockNeedsAReasonAndExtendsTheResolutionTarget() throws Exception {
        Session admin = manualTenant(register("Pause Org " + uniq()));
        Session agent = addUser(admin, "Agent", "SUPPORT_AGENT");
        Resp t = ticket(agent, "URGENT");            // 24x7, so the arithmetic is exact
        UUID id = t.id();
        Instant created = at(t, "createdAt"), dueBefore = sla(t, "resolution");
        post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "OPEN"));
        // a transition that is not allowed
        assertThat(post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "CLOSED")).status()).isEqualTo(409);
        assertThat(post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "RESOLVED")).status()).as("resolving needs a resolution").isEqualTo(422);
        Resp noReason = post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "PENDING_CUSTOMER"));
        assertThat(noReason.status()).as("pause reason is mandatory").isEqualTo(422);
        Resp paused = post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "PENDING_CUSTOMER", "note", "Waiting for the serial number"));
        assertThat(paused.status()).as(paused.body().toString()).isEqualTo(200);
        assertThat(paused.body().path("sla").path("resolution").path("state").asText()).isEqualTo("PAUSED");
        assertThat(paused.body().path("pauses").get(0).path("reason").asText()).contains("serial number");

        // pretend the pause started 30 minutes ago, then resume
        owner.update("UPDATE support.tickets SET sla_paused_at = now() - interval '30 minutes' WHERE id = ?", id);
        owner.update("UPDATE support.sla_pauses SET paused_at = now() - interval '30 minutes' WHERE ticket_id = ?", id);
        Resp resumed = post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "OPEN"));
        assertThat(resumed.status()).isEqualTo(200);
        assertThat(resumed.body().path("slaPausedMinutes").asInt()).isBetween(29, 31);
        Duration shift = Duration.between(dueBefore, sla(resumed, "resolution"));
        assertThat(shift.toMinutes()).as("the resolution target moves by the paused time").isBetween(29L, 31L);
        near(sla(resumed, "response"), created.plus(Duration.ofMinutes(15)));
        assertThat(resumed.body().path("sla").path("resolution").path("state").asText()).isEqualTo("OK");
        assertThat(resumed.body().path("pauses").get(0).path("countedMinutes").asInt()).isBetween(29, 31);

        // a customer reply while waiting reopens work and resumes the clock too
        post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "ON_HOLD", "note", "Vendor ticket raised"));
        owner.update("UPDATE support.tickets SET sla_paused_at = now() - interval '10 minutes' WHERE id = ?", id);
        Resp reply = post("/api/v1/tickets/" + id + "/comments", agent, Map.of("body", "Vendor says fixed", "fromCustomer", true));
        assertThat(reply.text("status")).as("on hold stays on hold until staff move it").isEqualTo("ON_HOLD");
        post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "OPEN"));
        Resp pend = post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "PENDING_CUSTOMER", "note", "Asked for logs"));
        assertThat(pend.status()).isEqualTo(200);
        Resp cust = post("/api/v1/tickets/" + id + "/comments", agent, Map.of("body", "Logs attached", "fromCustomer", true));
        assertThat(cust.text("status")).isEqualTo("OPEN");
        assertThat(cust.body().path("sla").path("resolution").path("state").asText()).isEqualTo("OK");
    }

    @Test
    void resolveCloseReopenAndFeedback() throws Exception {
        Session admin = manualTenant(register("Resolve Org " + uniq()));
        Session agent = addUser(admin, "Agent", "SUPPORT_AGENT");
        UUID id = ticketId(agent, "HIGH");
        assertThat(post("/api/v1/tickets/" + id + "/resolve", agent, Map.of("resolution", " ")).status()).isEqualTo(422);
        assertThat(post("/api/v1/tickets/" + id + "/feedback", agent, Map.of("rating", 5)).status()).as("not resolved yet").isEqualTo(409);
        Resp r = post("/api/v1/tickets/" + id + "/resolve", agent, Map.of("resolution", "Replaced the toner", "closureReason", "Fixed"));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        assertThat(r.text("status")).isEqualTo("RESOLVED");
        assertThat(r.body().path("resolvedAt").isNull()).isFalse();
        assertThat(r.body().path("firstResponseAt").isNull()).as("resolving counts as a response").isFalse();
        assertThat(r.body().path("sla").path("resolution").path("state").asText()).isEqualTo("MET");
        assertThat(post("/api/v1/tickets/" + id + "/resolve", agent, Map.of("resolution", "again")).status()).isEqualTo(409);

        assertThat(post("/api/v1/tickets/" + id + "/feedback", agent, Map.of("rating", 6)).status()).isEqualTo(422);
        assertThat(post("/api/v1/tickets/" + id + "/feedback", agent, Map.of("rating", 4, "comment", "Quick")).body().path("feedback").path("rating").asInt()).isEqualTo(4);
        assertThat(post("/api/v1/tickets/" + id + "/feedback", agent, Map.of("rating", 5)).status()).as("one feedback per ticket").isEqualTo(409);

        // reopen, resolve again, then close; a closed ticket is immutable
        assertThat(post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "OPEN")).body().path("resolvedAt").isNull()).isTrue();
        post("/api/v1/tickets/" + id + "/resolve", agent, Map.of("resolution", "Fixed for good"));
        Resp closed = post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "CLOSED"));
        assertThat(closed.text("status")).isEqualTo("CLOSED");
        assertThat(post("/api/v1/tickets/" + id + "/comments", agent, Map.of("body", "late")).status()).isEqualTo(409);
        assertThat(send(HttpMethod.PATCH, "/api/v1/tickets/" + id, agent, Map.of("subject", "renamed")).status()).isEqualTo(409);
        assertThat(post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "OPEN")).status()).as("only managers reopen closed tickets").isEqualTo(409);
        assertThat(post("/api/v1/tickets/" + id + "/status", admin, Map.of("status", "OPEN")).status()).isEqualTo(200);
        // history is complete
        List<String> path = new java.util.ArrayList<>();
        get("/api/v1/tickets/" + id, admin).body().path("history").forEach(h -> path.add(h.path("toStatus").asText()));
        assertThat(path).containsExactly("NEW", "RESOLVED", "OPEN", "RESOLVED", "CLOSED", "OPEN");
        assertThat(auditCount(admin.tenantId(), "ticket.resolved")).isEqualTo(2);
    }

    @Test
    void slaMonitorWarnsThenEscalatesExactlyOnceAndNotifiesTheRightPeople() throws Exception {
        Session admin = manualTenant(register("Monitor Org " + uniq()));
        Session agent = addUser(admin, "Agent", "SUPPORT_AGENT");
        Session boss = addUser(admin, "Boss", "SUPPORT_MANAGER");
        UUID id = ticketId(agent, "URGENT");
        post("/api/v1/tickets/" + id + "/assign", boss, Map.of("assigneeId", agent.userId().toString()));
        monitor.runOnce();
        assertThat(owner.queryForObject("SELECT count(*) FROM support.escalations WHERE ticket_id = ?", Long.class, id)).as("nothing is due yet").isZero();

        // 80 % of the response time has passed
        owner.update("UPDATE support.tickets SET response_warn_at = now() - interval '1 minute' WHERE id = ?", id);
        assertThat(monitor.runOnce()).isGreaterThanOrEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM support.escalations WHERE ticket_id = ? AND kind = 'RESPONSE_WARNING'", Long.class, id)).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.activities WHERE ticket_id = ? AND owner_id = ?", Long.class, id, agent.userId())).as("the assignee is told").isEqualTo(1);
        monitor.runOnce();
        assertThat(owner.queryForObject("SELECT count(*) FROM support.escalations WHERE ticket_id = ?", Long.class, id)).as("running again does not repeat the warning").isEqualTo(1);
        assertThat(get("/api/v1/tickets/" + id, agent).body().path("sla").path("response").path("state").asText()).isEqualTo("AT_RISK");

        // the response target is missed
        owner.update("UPDATE support.tickets SET response_due_at = now() - interval '1 minute' WHERE id = ?", id);
        monitor.runOnce(); monitor.runOnce();
        Resp t = get("/api/v1/tickets/" + id, agent);
        assertThat(t.body().path("sla").path("response").path("state").asText()).isEqualTo("BREACHED");
        assertThat(t.body().path("escalationLevel").asInt()).isEqualTo(1);
        assertThat(t.body().path("escalations").size()).isEqualTo(2);
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.activities WHERE ticket_id = ? AND owner_id = ? AND subject LIKE 'SLA breached%'", Long.class, id, boss.userId())).as("managers are told of a breach").isEqualTo(1);
        assertThat(auditCount(admin.tenantId(), "ticket.sla.breached")).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM integration.outbox_events WHERE tenant_id = ? AND event_type = 'ticket.escalated'", Long.class, admin.tenantId())).isEqualTo(1);
        // the task is reachable through the normal task API, filtered by ticket
        assertThat(get("/api/v1/tasks?ticketId=" + id, boss).body().path("total").asInt()).isGreaterThanOrEqualTo(1);

        // once the customer has had a first reply there are no more response alerts; a paused ticket gets no resolution alerts
        post("/api/v1/tickets/" + id + "/comments", agent, Map.of("body", "On it"));
        post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "ON_HOLD", "note", "Vendor"));
        owner.update("UPDATE support.tickets SET resolution_due_at = now() - interval '1 hour', resolution_warn_at = now() - interval '2 hours' WHERE id = ?", id);
        monitor.runOnce();
        assertThat(owner.queryForObject("SELECT count(*) FROM support.escalations WHERE ticket_id = ? AND kind LIKE 'RESOLUTION%'", Long.class, id)).as("clock is paused").isZero();
        post("/api/v1/tickets/" + id + "/status", agent, Map.of("status", "OPEN"));
        owner.update("UPDATE support.tickets SET resolution_due_at = now() - interval '1 hour', resolution_warn_at = now() - interval '2 hours' WHERE id = ?", id);
        monitor.runOnce();
        assertThat(owner.queryForObject("SELECT count(*) FROM support.escalations WHERE ticket_id = ? AND kind LIKE 'RESOLUTION%'", Long.class, id)).isEqualTo(2);
        assertThat(get("/api/v1/tickets/" + id, agent).body().path("escalationLevel").asInt()).isEqualTo(2);
        // resolved tickets are never escalated
        UUID done = ticketId(agent, "URGENT");
        post("/api/v1/tickets/" + done + "/resolve", agent, Map.of("resolution", "Done"));
        owner.update("UPDATE support.tickets SET resolution_due_at = now() - interval '1 hour', resolution_warn_at = now() - interval '2 hours' WHERE id = ?", done);
        monitor.runOnce();
        assertThat(owner.queryForObject("SELECT count(*) FROM support.escalations WHERE ticket_id = ?", Long.class, done)).isZero();
    }

    @Test
    void lateResolutionIsRecordedAsABreachEvenIfTheMonitorHasNotRunYet() throws Exception {
        Session admin = manualTenant(register("Late Org " + uniq()));
        Session agent = addUser(admin, "Agent", "SUPPORT_AGENT");
        UUID id = ticketId(agent, "URGENT");
        owner.update("UPDATE support.tickets SET response_due_at = now() - interval '2 hours', resolution_due_at = now() - interval '1 hour' WHERE id = ?", id);
        Resp r = post("/api/v1/tickets/" + id + "/resolve", agent, Map.of("resolution", "Fixed"));
        assertThat(r.body().path("sla").path("resolution").path("state").asText()).isEqualTo("MET_LATE");
        assertThat(r.body().path("sla").path("response").path("state").asText()).isEqualTo("MET_LATE");
        assertThat(r.body().path("escalations").size()).isEqualTo(2);
        monitor.runOnce();
        assertThat(owner.queryForObject("SELECT count(*) FROM support.escalations WHERE ticket_id = ?", Long.class, id)).isEqualTo(2);
    }

    @Test
    void supportConfigurationIsValidatedAndRestrictedToAuthorisedUsers() throws Exception {
        Session admin = register("Config Org " + uniq());
        Session agent = addUser(admin, "Agent", "SUPPORT_AGENT");
        Session mgr = addUser(admin, "Boss", "SUPPORT_MANAGER");
        var put = (java.util.function.Function<Map<String, Object>, Integer>) m -> { try { return send(HttpMethod.PUT, "/api/v1/settings", admin, m).status(); } catch (Exception e) { throw new RuntimeException(e); } };
        assertThat(put.apply(Map.of("support.hours.start", "9am"))).isEqualTo(422);
        assertThat(put.apply(Map.of("support.hours.start", "19:00"))).as("start after the current end").isEqualTo(422);
        assertThat(put.apply(Map.of("support.hours.days", "1,2,9"))).isEqualTo(422);
        assertThat(put.apply(Map.of("support.hours.days", "1,1"))).isEqualTo(422);
        assertThat(put.apply(Map.of("support.sla.pause_statuses", "RESOLVED"))).isEqualTo(422);
        assertThat(put.apply(Map.of("support.assignment.mode", "RANDOM"))).isEqualTo(422);
        assertThat(put.apply(Map.of("support.hours.start", "08:00", "support.hours.end", "20:00", "support.hours.days", "1,2,3,4,5,6"))).isEqualTo(200);
        assertThat(send(HttpMethod.PUT, "/api/v1/settings", agent, Map.of("support.hours.start", "10:00")).status()).isEqualTo(403);

        // new hours take effect on the next ticket
        Resp t = ticket(admin, "NORMAL");
        BusinessCalendar wider = BusinessCalendar.of("Asia/Kolkata", "08:00", "20:00", "1,2,3,4,5,6");
        near(sla(t, "response"), wider.plusWorkingMinutes(at(t, "createdAt"), 240));

        // SLA policies: everybody who works tickets can read them, only support.configure can change them
        Resp pol = get("/api/v1/sla-policies", agent);
        assertThat(pol.status()).isEqualTo(200);
        assertThat(pol.body().path("items").size()).isEqualTo(4);
        JsonPolicy p = new JsonPolicy(pol.body().path("items"), "HIGH");
        assertThat(send(HttpMethod.PATCH, "/api/v1/sla-policies/" + p.id, agent, Map.of("version", p.version, "responseMinutes", 30)).status()).isEqualTo(403);
        Resp changed = send(HttpMethod.PATCH, "/api/v1/sla-policies/" + p.id, mgr, Map.of("version", p.version, "responseMinutes", 30));
        assertThat(changed.status()).as(changed.body().toString()).isEqualTo(200);
        assertThat(send(HttpMethod.PATCH, "/api/v1/sla-policies/" + p.id, mgr, Map.of("version", changed.body().path("version").asInt(), "responseMinutes", 99999)).status())
            .as("response target cannot exceed the resolution target").isBetween(409, 422);
        // one policy per priority
        assertThat(post("/api/v1/sla-policies", mgr, Map.of("name", "Another high", "priority", "HIGH", "responseMinutes", 5, "resolutionMinutes", 10)).status()).isEqualTo(409);
        assertThat(post("/api/v1/ticket-categories", agent, Map.of("name", "Mine")).status()).isEqualTo(403);
        assertThat(post("/api/v1/ticket-categories", mgr, Map.of("name", "Warranty")).status()).isEqualTo(201);
    }

    record JsonPolicy(String id, int version) {
        JsonPolicy(com.fasterxml.jackson.databind.JsonNode items, String priority) { this(find(items, priority).path("id").asText(), find(items, priority).path("version").asInt()); }
        private static com.fasterxml.jackson.databind.JsonNode find(com.fasterxml.jackson.databind.JsonNode items, String priority) {
            for (var n : items) if (priority.equals(n.path("priority").asText())) return n;
            throw new IllegalStateException(priority);
        }
    }

    @Test
    void attachmentsFollowTicketAccessAndSearchAndDashboardWork() throws Exception {
        Session admin = manualTenant(register("Attach Org " + uniq()));
        Session a = addUser(admin, "Agent A", "SUPPORT_AGENT"), b = addUser(admin, "Agent B", "SUPPORT_AGENT");
        Resp t = ticket(a, "NORMAL");
        UUID id = t.id();
        post("/api/v1/tickets/" + id + "/assign", a, Map.of("assigneeId", a.userId().toString()));
        Resp up = upload(a, "screenshot.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0}, "TENANT", id);
        assertThat(up.status()).as(up.body().toString()).isEqualTo(201);
        assertThat(get("/api/v1/tickets/" + id, a).body().path("documents").size()).isEqualTo(1);
        assertThat(upload(b, "other.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0}, "TENANT", id).status()).as("B does not own the ticket").isEqualTo(404);
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        assertThat(upload(exec, "x.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0}, "TENANT", id).status()).as("no ticket.write").isEqualTo(403);

        // search finds it by number and respects scope
        String number = t.text("number");
        assertThat(get("/api/v1/search?q=" + number, a).body().path("tickets").size()).isEqualTo(1);
        assertThat(get("/api/v1/search?q=" + number, exec).body().path("tickets").size()).as("unassigned/own rule: assigned to A, created by A").isZero();
        // dashboard
        post("/api/v1/tickets/" + id + "/resolve", a, Map.of("resolution", "ok"));
        post("/api/v1/tickets/" + id + "/feedback", a, Map.of("rating", 5));
        UUID open = ticketId(a, "HIGH");
        Resp dash = get("/api/v1/analytics/dashboards/support", admin);
        assertThat(dash.status()).isEqualTo(200);
        assertThat(dash.body().path("open").asInt()).isEqualTo(1);
        assertThat(dash.body().path("unassigned").asInt()).isEqualTo(1);
        assertThat(dash.body().path("resolved30d").asInt()).isEqualTo(1);
        assertThat(dash.body().path("satisfaction").path("responses").asInt()).isEqualTo(1);
        assertThat(dash.body().path("scope").asText()).isEqualTo("ALL");
        assertThat(get("/api/v1/analytics/dashboards/support", b).body().path("scope").asText()).isEqualTo("OWN");
        assertThat(delete("/api/v1/tickets/" + open, a).status()).as("agents cannot delete").isEqualTo(403);
        assertThat(delete("/api/v1/tickets/" + open, admin).status()).isEqualTo(204);
    }
}
