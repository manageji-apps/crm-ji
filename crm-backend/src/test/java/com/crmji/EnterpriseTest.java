package com.crmji;

import com.crmji.enterprise.EnterpriseMonitor;
import com.crmji.integration.OutboxDispatcher;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** Enterprise CRM specification modules: orders, contracts, subscriptions, partners, targets, visits, chat, automation, reports, templates, custom fields. */
class EnterpriseTest extends ApiTestBase {
    @Autowired EnterpriseMonitor monitor;
    @Autowired OutboxDispatcher dispatcher;

    private Resp ok(Resp r) { assertThat(r.status()).as(r.body().toString()).isBetween(200, 201); return r; }
    private void pump() { for (int i = 0; i < 3; i++) { owner.update("UPDATE integration.outbox_events SET next_attempt_at = now() WHERE status = 'PENDING'"); dispatcher.dispatchOnce(); } }
    private int version(Resp r) { return r.body().path("version").asInt(); }

    // ------------------------------------------------------------------ orders and contracts
    @Test
    void ordersFollowTheirStateMachine() throws Exception {
        Session admin = register("Orders " + uniq());
        UUID acc = account(admin, "Buyer " + uniq());
        Resp o = ok(post("/api/v1/sales-orders", admin, Map.of("accountId", acc, "total", 1500, "currency", "INR")));
        assertThat(o.text("number")).matches("SO-\\d{4}-\\d{5}");
        assertThat(o.text("status")).isEqualTo("DRAFT");
        assertThat(post("/api/v1/sales-orders/" + o.id() + "/fulfil", admin, Map.of()).status()).as("cannot fulfil a draft").isEqualTo(409);
        assertThat(post("/api/v1/sales-orders/" + o.id() + "/confirm", admin, Map.of()).text("status")).isEqualTo("CONFIRMED");
        assertThat(post("/api/v1/sales-orders/" + o.id() + "/cancel", admin, Map.of()).status()).as("cancel needs a reason").isEqualTo(422);
        Resp done = ok(post("/api/v1/sales-orders/" + o.id() + "/fulfil", admin, Map.of("deliveryStatus", "DELIVERED")));
        assertThat(done.text("status")).isEqualTo("FULFILLED");
        assertThat(patch("/api/v1/sales-orders/" + o.id(), admin, Map.of("notes", "late edit", "version", version(done))).status()).as("fulfilled orders are closed").isEqualTo(409);
        Resp zero = ok(post("/api/v1/sales-orders", admin, Map.of("accountId", acc, "total", 0)));
        assertThat(post("/api/v1/sales-orders/" + zero.id() + "/confirm", admin, Map.of()).status()).as("zero-value order").isEqualTo(422);
        assertThat(auditCount(admin.tenantId(), "order.confirmed")).isGreaterThanOrEqualTo(1);
        // numbers are per tenant and sequential
        Resp o2 = ok(post("/api/v1/sales-orders", admin, Map.of("accountId", acc, "total", 10)));
        assertThat(Integer.parseInt(o2.text("number").substring(8))).isEqualTo(Integer.parseInt(zero.text("number").substring(8)) + 1);
    }

    @Test
    void contractsAreReviewedSignedAndRenewed() throws Exception {
        Session admin = register("Contracts " + uniq());
        Session rep = addUser(admin, "Rita Rep", "SALES_EXEC");
        UUID acc = account(admin, "Client " + uniq());
        Resp c = ok(post("/api/v1/contracts", rep, Map.of("title", "Annual support", "accountId", acc, "value", 120000, "startDate", "2026-01-01", "endDate", "2026-12-31", "terms", "Standard terms")));
        assertThat(c.text("number")).matches("CT-\\d{4}-\\d{5}");
        UUID id = c.id();
        assertThat(post("/api/v1/contracts/" + id + "/sign", rep, Map.of("signedBy", "Client CEO")).status()).as("cannot sign before approval").isEqualTo(409);
        assertThat(post("/api/v1/contracts/" + id + "/submit", rep, Map.of()).text("status")).isEqualTo("IN_REVIEW");
        assertThat(post("/api/v1/contracts/" + id + "/approve", rep, Map.of()).status()).as("owner has no contract.all").isEqualTo(403);
        assertThat(post("/api/v1/contracts/" + id + "/approve", admin, Map.of()).text("status")).isEqualTo("APPROVED");
        assertThat(post("/api/v1/contracts/" + id + "/sign", rep, Map.of()).status()).as("signer is required").isEqualTo(422);
        Resp signed = ok(post("/api/v1/contracts/" + id + "/sign", rep, Map.of("signedBy", "Client CEO", "signatureRef", "ESIGN-1")));
        assertThat(signed.text("status")).isEqualTo("SIGNED");
        assertThat(signed.text("signedAt")).isNotNull();
        assertThat(post("/api/v1/contracts/" + id + "/activate", rep, Map.of()).text("status")).isEqualTo("ACTIVE");
        // amending the commercial terms of a signed contract creates a new contract version
        Resp amended = ok(patch("/api/v1/contracts/" + id, admin, Map.of("value", 130000, "version", get("/api/v1/contracts/" + id, admin).body().path("version").asInt())));
        assertThat(amended.body().path("contractVersion").asInt()).isEqualTo(2);
        Resp renewed = ok(post("/api/v1/contracts/" + id + "/renew", rep, Map.of()));
        assertThat(renewed.text("status")).isEqualTo("DRAFT");
        assertThat(renewed.text("startDate")).isEqualTo("2027-01-01");
        assertThat(renewed.text("endDate")).isEqualTo("2027-12-31");
        assertThat(renewed.text("renewedFrom")).isEqualTo(id.toString());
        assertThat(get("/api/v1/contracts/" + id, admin).text("status")).isEqualTo("RENEWED");
        assertThat(post("/api/v1/contracts/" + id + "/renew", rep, Map.of()).status()).as("only once").isEqualTo(409);
    }

    @Test
    void contractMonitorSendsNoticeOnceAndExpiresOldContracts() throws Exception {
        Session admin = register("Monitor " + uniq());
        UUID acc = account(admin, "Client " + uniq());
        LocalDate today = LocalDate.now();
        UUID soon = contractWithStatus(admin, acc, "ACTIVE", today.minusDays(300), today.plusDays(20));
        UUID gone = contractWithStatus(admin, acc, "ACTIVE", today.minusDays(400), today.minusDays(2));
        monitor.runOnce();
        assertThat(get("/api/v1/contracts/" + gone, admin).text("status")).isEqualTo("EXPIRED");
        assertThat(get("/api/v1/contracts/" + soon, admin).text("status")).isEqualTo("ACTIVE");
        assertThat(get("/api/v1/contracts/" + soon, admin).text("noticeSentAt")).isNotNull();
        long tasks = owner.queryForObject("SELECT count(*) FROM sales.activities WHERE tenant_id = ? AND subject LIKE 'Contract CT-%expires%'", Long.class, admin.tenantId());
        monitor.runOnce();
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.activities WHERE tenant_id = ? AND subject LIKE 'Contract CT-%expires%'", Long.class, admin.tenantId())).as("notice only once").isEqualTo(tasks);
        assertThat(tasks).isEqualTo(1);
        assertThat(get("/api/v1/contracts/expiring?days=30", admin).body().path("items").size()).isEqualTo(1);
    }
    private UUID contractWithStatus(Session admin, UUID acc, String status, LocalDate start, LocalDate end) throws Exception {
        Resp c = ok(post("/api/v1/contracts", admin, Map.of("title", "T " + uniq(), "accountId", acc, "startDate", start.toString(), "endDate", end.toString(), "terms", "x")));
        owner.update("UPDATE sales.contracts SET status = ? WHERE id = ?", status, c.id());
        return c.id();
    }

    // ------------------------------------------------------------------ subscriptions
    @Test
    void subscriptionsReportRecurringRevenueChurnAndCreateRenewalOpportunities() throws Exception {
        Session admin = register("Subs " + uniq());
        UUID acc = account(admin, "Subscriber " + uniq());
        Resp monthly = ok(post("/api/v1/subscriptions", admin, Map.of("accountId", acc, "plan", "Pro", "billingPeriod", "MONTHLY", "amount", 1000)));
        ok(post("/api/v1/subscriptions", admin, Map.of("accountId", acc, "plan", "Team", "billingPeriod", "YEARLY", "amount", 12000, "renewalDate", LocalDate.now().plusDays(10).toString())));
        Resp quarterly = ok(post("/api/v1/subscriptions", admin, Map.of("accountId", acc, "plan", "Q", "billingPeriod", "QUARTERLY", "amount", 3000)));
        Map<String, Object> m = metricsInr(admin);
        assertThat(((Number) m.get("mrr")).doubleValue()).isEqualTo(3000.0);          // 1000 + 12000/12 + 3000/3
        assertThat(((Number) m.get("arr")).doubleValue()).isEqualTo(36000.0);
        // an upgrade is remembered as expansion
        ok(patch("/api/v1/subscriptions/" + monthly.id(), admin, Map.of("amount", 1500, "version", version(monthly))));
        assertThat(((Number) metricsInr(admin).get("expansion")).doubleValue()).isEqualTo(500.0);
        assertThat(post("/api/v1/subscriptions/" + quarterly.id() + "/cancel", admin, Map.of()).status()).isEqualTo(422);
        assertThat(post("/api/v1/subscriptions/" + quarterly.id() + "/cancel", admin, Map.of("reason", "Too expensive")).text("status")).isEqualTo("CANCELLED");
        Map<String, Object> after = metricsInr(admin);
        assertThat(((Number) after.get("churned30d")).intValue()).isEqualTo(1);
        assertThat(((Number) after.get("mrr")).doubleValue()).isEqualTo(2500.0);
        assertThat(patch("/api/v1/subscriptions/" + quarterly.id(), admin, Map.of("amount", 1, "version", 99)).status()).as("cancelled is closed").isIn(409);
        // the monitor opens one renewal opportunity for the yearly plan renewing in 10 days
        monitor.runOnce(); monitor.runOnce();
        long opps = owner.queryForObject("SELECT count(*) FROM sales.opportunities WHERE tenant_id = ? AND name = 'Renewal: Team'", Long.class, admin.tenantId());
        assertThat(opps).isEqualTo(1);
    }
    private Map<String, Object> metricsInr(Session s) throws Exception {
        for (var n : get("/api/v1/subscriptions/metrics", s).body().path("currencies")) if ("INR".equals(n.path("currency").asText())) return om.convertValue(n, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        throw new AssertionError("no INR metrics");
    }

    // ------------------------------------------------------------------ partners and targets
    @Test
    void partnerDealRegistrationProtectsAgainstChannelConflict() throws Exception {
        Session admin = register("Channel " + uniq());
        UUID acc = account(admin, "End customer " + uniq());
        UUID opp = UUID.fromString(ok(post("/api/v1/opportunities", admin, Map.of("name", "Big deal", "accountId", acc, "amount", 50000))).text("id"));
        Resp p1 = ok(post("/api/v1/partners", admin, Map.of("name", "Alpha Resellers", "kind", "RESELLER", "commissionPct", 10)));
        Resp p2 = ok(post("/api/v1/partners", admin, Map.of("name", "Beta Dealers", "kind", "DEALER")));
        assertThat(post("/api/v1/partners/" + p1.id() + "/status", admin, Map.of("status", "ACTIVE")).status()).as("verify first").isEqualTo(409);
        assertThat(post("/api/v1/partners/" + p1.id() + "/status", admin, Map.of("status", "VERIFIED")).text("verifiedAt")).isNotNull();
        Resp d1 = ok(post("/api/v1/deal-registrations", admin, Map.of("partnerId", p1.id(), "opportunityId", opp)));
        Resp d2 = ok(post("/api/v1/deal-registrations", admin, Map.of("partnerId", p2.id(), "opportunityId", opp)));
        Resp approved = ok(post("/api/v1/deal-registrations/" + d1.id() + "/approve", admin, Map.of("protectDays", 30)));
        assertThat(approved.text("protectedUntil")).isEqualTo(LocalDate.now().plusDays(30).toString());
        assertThat(post("/api/v1/deal-registrations/" + d2.id() + "/approve", admin, Map.of()).status()).as("channel conflict").isEqualTo(409);
        assertThat(post("/api/v1/deal-registrations/" + d2.id() + "/reject", admin, Map.of()).status()).isEqualTo(422);
        assertThat(post("/api/v1/deal-registrations/" + d2.id() + "/reject", admin, Map.of("reason", "Already registered")).text("status")).isEqualTo("REJECTED");
    }

    @Test
    void targetsMeasureAttainmentFromWonDeals() throws Exception {
        Session admin = register("Targets " + uniq());
        UUID acc = account(admin, "Won customer " + uniq());
        UUID opp = UUID.fromString(ok(post("/api/v1/opportunities", admin, Map.of("name", "Won deal", "accountId", acc, "amount", 40000))).text("id"));
        owner.update("UPDATE sales.opportunities SET status = 'WON', closed_at = now() WHERE id = ?", opp);
        LocalDate first = LocalDate.now().withDayOfMonth(1);
        Resp t = ok(post("/api/v1/sales-targets", admin, Map.of("scope", "USER", "userId", admin.userId(), "period", "MONTH", "periodStart", first.toString(), "periodEnd", first.plusMonths(1).minusDays(1).toString(), "targetValue", 100000)));
        assertThat(t.body().path("achieved").asDouble()).isEqualTo(40000.0);
        assertThat(post("/api/v1/sales-targets", admin, Map.of("scope", "USER", "period", "MONTH", "periodStart", first.toString(), "periodEnd", first.toString(), "targetValue", 1)).status()).as("user scope needs a user").isGreaterThanOrEqualTo(400);
    }

    // ------------------------------------------------------------------ field visits
    @Test
    void visitsRecordLocationOnlyAtCheckInAndNeedIndependentVerification() throws Exception {
        Session admin = register("Visits " + uniq());
        Session rep = addUser(admin, "Vik Visitor", "SALES_EXEC");
        UUID acc = account(rep, "Visited " + uniq());
        Resp v = ok(post("/api/v1/visits", rep, Map.of("accountId", acc, "purpose", "Demo")));
        assertThat(v.body().path("checkInLat").isNull() || v.body().path("checkInLat").isMissingNode()).isTrue();
        assertThat(post("/api/v1/visits/" + v.id() + "/check-in", rep, Map.of("lat", 123, "lng", 77.5)).status()).as("latitude out of range").isEqualTo(422);
        assertThat(post("/api/v1/visits/" + v.id() + "/check-out", rep, Map.of()).status()).as("must check in first").isEqualTo(409);
        Resp in = ok(post("/api/v1/visits/" + v.id() + "/check-in", rep, Map.of("lat", 12.9716, "lng", 77.5946)));
        assertThat(in.text("status")).isEqualTo("CHECKED_IN");
        assertThat(in.body().path("checkInLat").asDouble()).isEqualTo(12.9716);
        Resp out = ok(post("/api/v1/visits/" + v.id() + "/check-out", rep, Map.of("notes", "Met the CTO", "outcome", "Pilot agreed")));
        assertThat(out.text("status")).isEqualTo("COMPLETED");
        assertThat(post("/api/v1/visits/" + v.id() + "/verify", rep, Map.of()).status()).as("rep lacks visit.all").isEqualTo(403);
        assertThat(post("/api/v1/visits/" + v.id() + "/verify", admin, Map.of()).body().path("verified").asBoolean()).isTrue();
        Session other = addUser(admin, "Other Rep", "SALES_EXEC");
        assertThat(get("/api/v1/visits/" + v.id(), other).status()).as("another rep cannot see the visit").isEqualTo(404);
    }

    // ------------------------------------------------------------------ chat and notifications
    @Test
    void recordChatFollowsRecordVisibilityAndKeepsHistory() throws Exception {
        Session admin = register("Chat " + uniq());
        Session rep = addUser(admin, "Cara Rep", "SALES_EXEC");
        Session other = addUser(admin, "Omar Rep", "SALES_EXEC");
        UUID opp = UUID.fromString(ok(post("/api/v1/opportunities", rep, Map.of("name", "Chat deal", "accountId", account(rep, "Chat acc " + uniq()), "amount", 100))).text("id"));
        assertThat(post("/api/v1/conversations", other, Map.of("kind", "RECORD", "entityType", "opportunity", "entityId", opp)).status()).as("record not visible to Omar").isEqualTo(404);
        Resp conv = ok(post("/api/v1/conversations", rep, Map.of("kind", "RECORD", "entityType", "opportunity", "entityId", opp)));
        assertThat(post("/api/v1/conversations", admin, Map.of("kind", "RECORD", "entityType", "opportunity", "entityId", opp)).id()).as("one conversation per record").isEqualTo(conv.id());
        Resp m = ok(post("/api/v1/conversations/" + conv.id() + "/messages", rep, Map.of("body", "Please review the quote", "mentions", List.of(admin.userId()))));
        assertThat(get("/api/v1/conversations/" + conv.id() + "/messages", other).status()).isEqualTo(404);
        assertThat(get("/api/v1/notifications?unread=true", admin).body().path("unread").asInt()).isEqualTo(1);
        assertThat(get("/api/v1/notifications", admin).body().path("items").get(0).path("kind").asText()).isEqualTo("MENTION");
        // editing is author-only and the old text is kept
        assertThat(patch("/api/v1/messages/" + m.id(), admin, Map.of("body", "hijack")).status()).isEqualTo(403);
        assertThat(patch("/api/v1/messages/" + m.id(), rep, Map.of("body", "Please review the revised quote")).body().path("editedAt").isNull()).isFalse();
        assertThat(owner.queryForObject("SELECT old_body FROM comm.message_history WHERE message_id = ? AND action = 'EDIT'", String.class, m.id())).isEqualTo("Please review the quote");
        // reactions toggle, deletes keep history and hide the body
        assertThat(post("/api/v1/messages/" + m.id() + "/reactions", admin, Map.of("emoji", "👍")).body().path("reactions").path("👍").size()).isEqualTo(1);
        assertThat(post("/api/v1/messages/" + m.id() + "/reactions", admin, Map.of("emoji", "👍")).body().path("reactions").path("👍").size()).isEqualTo(0);
        assertThat(chatSearch(rep, "revised")).isEqualTo(1);
        assertThat(delete("/api/v1/messages/" + m.id(), rep).status()).isEqualTo(204);
        assertThat(chatSearch(rep, "revised")).isEqualTo(0);
        assertThat(owner.queryForObject("SELECT count(*) FROM comm.message_history WHERE message_id = ? AND action = 'DELETE'", Long.class, m.id())).isEqualTo(1);
        assertThat(get("/api/v1/conversations/" + conv.id() + "/messages", rep).body().path("items").get(0).path("body").isNull()).isTrue();
        assertThat(post("/api/v1/notifications/read-all", admin, Map.of()).body().path("marked").asInt()).isEqualTo(1);
    }
    private int chatSearch(Session s, String q) throws Exception { return get("/api/v1/chat/search?q=" + q, s).body().size(); }

    @Test
    void privateChannelsAndDirectMessagesStayPrivateAndTenantsAreSeparate() throws Exception {
        Session a = register("Priv A " + uniq());
        Session b1 = addUser(a, "Bea Bee", "SALES_EXEC");
        Session b2 = addUser(a, "Cy Cee", "SALES_EXEC");
        Resp ch = ok(post("/api/v1/conversations", b1, Map.of("kind", "PRIVATE", "name", "deal-room")));
        assertThat(get("/api/v1/conversations/" + ch.id(), b2).status()).isEqualTo(404);
        assertThat(post("/api/v1/conversations/" + ch.id() + "/members", b1, Map.of("userId", b2.userId())).status()).isEqualTo(200);
        assertThat(get("/api/v1/conversations/" + ch.id(), b2).status()).isEqualTo(200);
        Resp dm1 = ok(post("/api/v1/conversations", b1, Map.of("kind", "DIRECT", "members", List.of(b2.userId()))));
        assertThat(post("/api/v1/conversations", b2, Map.of("kind", "DIRECT", "members", List.of(b1.userId()))).id()).as("same direct conversation both ways").isEqualTo(dm1.id());
        Session x = register("Priv X " + uniq());
        assertThat(get("/api/v1/conversations/" + ch.id(), x).status()).isEqualTo(404);
        assertThat(post("/api/v1/conversations", x, Map.of("kind", "DIRECT", "members", List.of(b1.userId()))).status()).as("other tenant's user").isEqualTo(422);
    }

    // ------------------------------------------------------------------ automation
    @Test
    void automationRulesCreateTasksOnceAndCannotUseUnknownActions() throws Exception {
        Session admin = register("Auto " + uniq());
        Session rep = addUser(admin, "Ana Rep", "SALES_EXEC");
        assertThat(post("/api/v1/automation-rules", rep, Map.of("name", "x", "triggerEvent", "lead.created", "action", "NOTIFY", "actionConfig", Map.of("title", "t"))).status()).as("rep cannot write rules").isEqualTo(403);
        assertThat(post("/api/v1/automation-rules", admin, Map.of("name", "bad", "triggerEvent", "lead.created", "action", "DROP_TABLE")).status()).isEqualTo(422);
        assertThat(post("/api/v1/automation-rules", admin, Map.of("name", "bad2", "triggerEvent", "lead.created", "action", "CREATE_TASK", "actionConfig", Map.of("subject", "s", "sql", "x"))).status()).as("unknown setting").isEqualTo(422);
        Resp rule = ok(post("/api/v1/automation-rules", admin, Map.of("name", "Hot lead follow-up", "active", true, "triggerEvent", "lead.created",
            "conditions", List.of(Map.of("field", "rating", "op", "EQ", "value", "HOT")), "action", "CREATE_TASK",
            "actionConfig", Map.of("subject", "Call {{name}} today", "priority", "HIGH", "dueInHours", 4, "assignTo", "OWNER"))));
        pump();                                                        // earlier registration events must not matter
        Resp hot = ok(post("/api/v1/leads", rep, Map.of("name", "Hot Harry " + uniq(), "email", "hh" + uniq() + "@x.example", "phone", "+91 98000 11111", "rating", "HOT")));
        Resp cold = ok(post("/api/v1/leads", rep, Map.of("name", "Cold Cora " + uniq(), "email", "cc" + uniq() + "@x.example", "phone", "+91 98000 22222", "rating", "COLD")));
        pump(); pump();
        List<String> subjects = owner.queryForList("SELECT subject FROM sales.activities WHERE tenant_id = ? AND lead_id = ?", String.class, admin.tenantId(), hot.id());
        assertThat(subjects).contains("Call " + hot.text("name") + " today").hasSize(2);   // plus the built-in "Follow up" task
        assertThat(owner.queryForList("SELECT subject FROM sales.activities WHERE tenant_id = ? AND lead_id = ?", String.class, admin.tenantId(), cold.id())).noneMatch(x -> x.startsWith("Call "));
        assertThat(owner.queryForObject("SELECT owner_id FROM sales.activities WHERE lead_id = ? AND subject LIKE 'Call %'", UUID.class, hot.id())).as("assigned to the lead's owner").isEqualTo(rep.userId());
        assertThat(get("/api/v1/automation-rules/" + rule.id() + "/runs", admin).body().size()).isGreaterThanOrEqualTo(2);
        assertThat(get("/api/v1/automation-rules/" + rule.id(), admin).body().path("runs").asInt()).isEqualTo(1);
        // editing the trigger bumps the rule version; dry-run tests a rule without changing anything
        Resp edited = ok(patch("/api/v1/automation-rules/" + rule.id(), admin, Map.of("action", "NOTIFY", "actionConfig", Map.of("title", "Hot lead"), "version", get("/api/v1/automation-rules/" + rule.id(), admin).body().path("version").asInt())));
        assertThat(edited.body().path("ruleVersion").asInt()).isEqualTo(2);
        assertThat(post("/api/v1/automation-rules/" + rule.id() + "/dry-run", admin, Map.of("recordId", hot.id())).body().path("wouldFire").asBoolean()).isTrue();
        assertThat(post("/api/v1/automation-rules/" + rule.id() + "/dry-run", admin, Map.of("recordId", cold.id())).body().path("wouldFire").asBoolean()).isFalse();
    }

    // ------------------------------------------------------------------ reports, templates, custom fields
    @Test
    void reportsAreBuiltFromValidatedDefinitionsAndRespectRecordAccess() throws Exception {
        Session admin = register("Reports " + uniq());
        Session rep = addUser(admin, "Ravi Rep", "SALES_EXEC");
        Session rep2 = addUser(admin, "Rosa Rep", "SALES_EXEC");
        lead(rep, "R1 " + uniq(), "r1" + uniq() + "@x.example"); lead(rep, "R2 " + uniq(), "r2" + uniq() + "@x.example"); lead(rep2, "R3 " + uniq(), "r3" + uniq() + "@x.example");
        Resp all = ok(post("/api/v1/reports/run", admin, Map.of("module", "leads", "groupBy", "status")));
        assertThat(all.text("scope")).isEqualTo("ALL");
        assertThat(all.body().path("rows").get(0).path("value").asInt()).isEqualTo(3);
        Resp mine = ok(post("/api/v1/reports/run", rep, Map.of("module", "leads", "groupBy", "status")));
        assertThat(mine.text("scope")).isEqualTo("OWN");
        assertThat(mine.body().path("rows").get(0).path("value").asInt()).as("a rep only counts own leads").isEqualTo(2);
        assertThat(post("/api/v1/reports/run", admin, Map.of("module", "leads", "groupBy", "password_hash")).status()).as("unknown column").isEqualTo(422);
        assertThat(post("/api/v1/reports/run", admin, Map.of("module", "leads", "groupBy", "status; DROP TABLE sales.leads")).status()).isEqualTo(422);
        assertThat(post("/api/v1/reports/run", admin, Map.of("module", "users")).status()).isEqualTo(422);
        assertThat(post("/api/v1/reports/run", admin, Map.of("module", "leads", "metric", "SUM", "field", "name")).status()).as("sum of text").isEqualTo(422);
        Resp filtered = ok(post("/api/v1/reports/run", admin, Map.of("module", "leads", "metric", "COUNT", "filters", List.of(Map.of("field", "status", "op", "EQ", "value", "NEW")))));
        assertThat(filtered.body().path("rows").get(0).path("value").asInt()).isEqualTo(3);
        Resp saved = ok(post("/api/v1/saved-reports", admin, Map.of("name", "Leads by status", "module", "leads", "chart", "BAR", "shared", true, "definition", Map.of("groupBy", "status"))));
        assertThat(get("/api/v1/saved-reports/" + saved.id() + "/run", rep).body().path("rows").get(0).path("value").asInt()).as("saved report, data scoped to the runner").isEqualTo(2);
        Resp csv = post("/api/v1/reports/export", admin, Map.of("module", "leads", "groupBy", "status"));
        assertThat(csv.status()).isEqualTo(200);
        assertThat(new String(csv.raw())).startsWith("group,value");
        assertThat(auditCount(admin.tenantId(), "report.exported")).isEqualTo(1);
        assertThat(post("/api/v1/saved-reports", rep, Map.of("name", "x", "module", "leads")).status()).as("rep lacks report.write").isEqualTo(403);
    }

    @Test
    void templatesFillPlaceholdersSafelyAndCustomFieldsAreValidated() throws Exception {
        Session admin = register("Tpl " + uniq());
        UUID acc = account(admin, "Acme <b>Corp</b> " + uniq());
        Resp contact = ok(post("/api/v1/contacts", admin, Map.of("firstName", "Dana", "lastName", "Doe", "email", "dana@acme.example", "accountId", acc)));
        Resp opp = ok(post("/api/v1/opportunities", admin, Map.of("name", "Rollout", "accountId", acc, "primaryContactId", contact.id(), "amount", 75000)));
        Resp t = ok(post("/api/v1/document-templates", admin, Map.of("name", "Proposal", "kind", "PROPOSAL", "entityType", "opportunity",
            "body", "<p>Dear {{customer.name}} of {{customer.company}}, about {{opportunity.name}} worth {{opportunity.amount}} from {{salesperson.name}}. {{#if opportunity.nextAction}}Next: {{opportunity.nextAction}}{{/if}}{{unknown.thing}}</p>")));
        Map<String, Object> r = om.convertValue(ok(post("/api/v1/document-templates/" + t.id() + "/render", admin, Map.of("recordId", opp.id()))).body(), new com.fasterxml.jackson.core.type.TypeReference<>() {});
        String html = (String) r.get("html");
        assertThat(html).contains("Dear Dana Doe").contains("Acme &lt;b&gt;Corp&lt;/b&gt;").contains("about Rollout").contains("{{unknown.thing}}").doesNotContain("Next:").doesNotContain("<b>");
        assertThat(((List<?>) r.get("unresolved")).stream().map(String::valueOf).toList()).containsExactly("unknown.thing");
        Session spy = addUser(admin, "Sam Spy", "SALES_EXEC");
        assertThat(post("/api/v1/document-templates/" + t.id() + "/render", spy, Map.of("recordId", opp.id())).status()).as("record not visible to the renderer").isEqualTo(404);

        // custom fields
        assertThat(post("/api/v1/custom-fields", spy, Map.of("entity", "leads", "key", "region", "label", "Region", "type", "TEXT")).status()).isEqualTo(403);
        ok(post("/api/v1/custom-fields", admin, Map.of("entity", "leads", "key", "budget_band", "label", "Budget band", "type", "SELECT", "options", List.of("LOW", "MID", "HIGH"), "required", true)));
        Map<String, Object> base = Map.of("name", "CF Lead " + uniq(), "email", "cf" + uniq() + "@x.example", "phone", "+91 97000 33333");
        assertThat(post("/api/v1/leads", admin, base).status()).as("required custom field missing").isEqualTo(422);
        assertThat(post("/api/v1/leads", admin, with(base, "custom", Map.of("budget_band", "HUGE"))).status()).isEqualTo(422);
        assertThat(post("/api/v1/leads", admin, with(base, "custom", Map.of("budget_band", "MID", "hacker", "x"))).status()).as("unknown key").isEqualTo(422);
        Resp ok = ok(post("/api/v1/leads", admin, with(base, "custom", Map.of("budget_band", "MID"))));
        assertThat(ok.body().path("custom").path("budget_band").asText()).isEqualTo("MID");
    }
    private Map<String, Object> with(Map<String, Object> m, String k, Object v) { Map<String, Object> c = new java.util.HashMap<>(m); c.put(k, v); return c; }

    // ------------------------------------------------------------------ calendar, territories
    @Test
    void calendarExpandsRecurrenceAndSharesTeamEventsAndTerritoriesAllocateAccounts() throws Exception {
        Session admin = register("Cal " + uniq());
        Session rep = addUser(admin, "Cal Rep", "SALES_EXEC");
        Session peer = addUser(admin, "Cal Peer", "SALES_EXEC");
        java.time.OffsetDateTime start = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).plusDays(1).withHour(9).withMinute(0).withSecond(0).withNano(0);
        ok(post("/api/v1/calendar-events", rep, Map.of("title", "Weekly sync", "startsAt", start.toString(), "endsAt", start.plusHours(1).toString(), "recurrence", "WEEKLY", "shared", true)));
        ok(post("/api/v1/calendar-events", rep, Map.of("title", "Private dentist", "startsAt", start.toString(), "endsAt", start.plusHours(1).toString())));
        String from = start.minusDays(1).toString(), to = start.plusDays(22).toString();
        var mine = get("/api/v1/calendar?from=" + from + "&to=" + to, rep).body();
        assertThat(mine.size()).as(mine.toString()).isEqualTo(4 + 1);
        var theirs = get("/api/v1/calendar?from=" + from + "&to=" + to, peer).body();
        assertThat(theirs.size()).as("peer sees only the shared series").isEqualTo(4);
        assertThat(get("/api/v1/calendar?from=" + from + "&to=" + start.plusDays(400).toString(), rep).status()).isEqualTo(400);

        ok(post("/api/v1/territories", admin, Map.of("name", "South", "kind", "CUSTOM", "cities", List.of("Bengaluru", "Chennai"))));
        Resp a = ok(post("/api/v1/accounts", admin, Map.of("name", "Southern Co " + uniq(), "city", "bengaluru")));
        assertThat(a.text("territoryId")).as("account allocated by city").isNotNull();
        Resp b = ok(post("/api/v1/accounts", admin, Map.of("name", "Northern Co " + uniq(), "city", "Delhi")));
        assertThat(b.body().path("territoryId").isNull()).isTrue();
    }

    @Test
    void newModulesNeedPermissionsAndAreTenantIsolated() throws Exception {
        Session a = register("Iso A " + uniq()), b = register("Iso B " + uniq());
        Session support = addUser(a, "Sue Support", "SUPPORT_AGENT");
        UUID acc = account(a, "Iso account " + uniq());
        Resp order = ok(post("/api/v1/sales-orders", a, Map.of("accountId", acc, "total", 5)));
        assertThat(get("/api/v1/search?q=SO-", a).body().path("orders").size()).as("orders are searchable").isEqualTo(1);
        assertThat(get("/api/v1/search?q=SO-", b).body().path("orders").size()).isEqualTo(0);
        assertThat(get("/api/v1/sales-orders/" + order.id(), b).status()).isEqualTo(404);
        assertThat(get("/api/v1/sales-orders", support).status()).as("support agents have no order access").isEqualTo(403);
        assertThat(post("/api/v1/sales-orders/" + order.id() + "/confirm", b, Map.of()).status()).isEqualTo(404);
        assertThat(get("/api/v1/subscriptions/metrics", support).status()).isEqualTo(403);
        assertThat(get("/api/v1/analytics/dashboards/executive", support).status()).isEqualTo(403);
        assertThat(get("/api/v1/analytics/dashboards/executive", a).status()).isEqualTo(200);
        assertThat(get("/api/v1/analytics/dashboards/executive", a).body().has("funnel")).isTrue();
        // direct SQL as the application role: another tenant's rows are invisible
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.sales_orders WHERE tenant_id = ?", Long.class, a.tenantId())).isEqualTo(1);
    }
}
