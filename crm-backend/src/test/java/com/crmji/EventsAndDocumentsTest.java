package com.crmji;

import com.crmji.integration.ConsumerRunner;
import com.crmji.integration.Event;
import com.crmji.integration.EventPublisher;
import com.crmji.integration.InProcessEventPublisher;
import com.crmji.integration.OutboxDispatcher;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import static org.assertj.core.api.Assertions.assertThat;

/** Acceptance: outbox survives broker outages (#29), consumers are idempotent (#30), lead assignment workflow (#22), documents (#25). */
@Import(EventsAndDocumentsTest.FlakyBroker.class)
class EventsAndDocumentsTest extends ApiTestBase {
    @Autowired OutboxDispatcher dispatcher;
    @Autowired ConsumerRunner runner;
    @Autowired FlakyBroker.Switch broker;

    @TestConfiguration
    static class FlakyBroker {
        static class Switch { final AtomicBoolean down = new AtomicBoolean(); }
        @Bean Switch brokerSwitch() { return new Switch(); }
        /** Simulates RabbitMQ: refuses to publish while "down", otherwise behaves like the in-process publisher. */
        @Bean @Primary EventPublisher flaky(ConsumerRunner runner, Switch sw) {
            InProcessEventPublisher real = new InProcessEventPublisher(runner);
            return e -> { if (sw.down.get()) throw new IllegalStateException("broker unavailable"); real.publish(e); };
        }
    }

    /** The shared test database keeps events other test classes left unprocessed; the dispatcher claims a limited batch, so start each test without that backlog. */
    @org.junit.jupiter.api.BeforeEach
    void clearOutboxBacklog() { owner.update("UPDATE integration.outbox_events SET status = 'PUBLISHED', published_at = now() WHERE status IN ('PENDING','PROCESSING','FAILED')"); }

    private void drain() { for (int i = 0; i < 5; i++) { owner.update("UPDATE integration.outbox_events SET next_attempt_at = now() WHERE status = 'PENDING'"); dispatcher.dispatchOnce(); } }

    @Test
    void outboxKeepsEventsDuringABrokerOutageAndDeliversAfterRecovery() throws Exception {
        broker.down.set(true);
        Session admin = register("Outbox " + uniq());
        UUID lead = lead(admin, "Outage Lead", "outage@lead.test");
        assertThat(owner.queryForObject("SELECT count(*) FROM integration.outbox_events WHERE tenant_id = ? AND event_type = 'lead.created' AND aggregate_id = ?", Long.class, admin.tenantId(), lead)).isEqualTo(1L);
        dispatcher.dispatchOnce();
        Map<String, Object> row = owner.queryForMap("SELECT status, attempts, last_error FROM integration.outbox_events WHERE aggregate_id = ? AND event_type = 'lead.created'", lead);
        assertThat(row.get("status")).as("event is not lost while the broker is down").isEqualTo("PENDING");
        assertThat(((Number) row.get("attempts")).intValue()).isEqualTo(1);
        assertThat(String.valueOf(row.get("last_error"))).contains("broker unavailable");
        assertThat(get("/api/v1/leads/" + lead, admin).body().path("ownerId").isNull()).as("workflow has not run yet").isTrue();

        broker.down.set(false);
        drain();
        assertThat(owner.queryForObject("SELECT status FROM integration.outbox_events WHERE aggregate_id = ? AND event_type = 'lead.created'", String.class, lead)).isEqualTo("PUBLISHED");
        // lead assignment workflow ran: owner assigned, first follow-up scheduled, response timer started
        Resp l = get("/api/v1/leads/" + lead, admin);
        assertThat(l.body().path("ownerId").asText()).isEqualTo(admin.userId().toString());
        assertThat(l.body().path("responseDueAt").isNull()).isFalse();
        Resp tasks = get("/api/v1/tasks?leadId=" + lead, admin);
        assertThat(tasks.body().path("total").asInt()).isEqualTo(1);
        assertThat(tasks.body().path("items").get(0).path("subject").asText()).startsWith("Follow up with");
        assertThat(get("/api/v1/leads/" + lead + "/history", admin).body().path("assignments").size()).isEqualTo(1);
    }

    @Test
    void eventsThatKeepFailingAreParkedAsFailedAfterTheRetryLimit() throws Exception {
        broker.down.set(true);
        Session admin = register("Poison " + uniq());
        UUID lead = lead(admin, "Poison Lead", "poison@lead.test");
        for (int i = 0; i < 9; i++) { owner.update("UPDATE integration.outbox_events SET next_attempt_at = now() WHERE status = 'PENDING'"); dispatcher.dispatchOnce(); }
        broker.down.set(false);
        assertThat(owner.queryForObject("SELECT status FROM integration.outbox_events WHERE aggregate_id = ? AND event_type = 'lead.created'", String.class, lead)).isEqualTo("FAILED");
        drain();
        assertThat(owner.queryForObject("SELECT status FROM integration.outbox_events WHERE aggregate_id = ? AND event_type = 'lead.created'", String.class, lead)).as("FAILED events wait for an operator replay").isEqualTo("FAILED");
    }

    @Test
    void consumersHandleDuplicateDeliveryExactlyOnceInEffect() throws Exception {
        broker.down.set(false);
        Session admin = register("Idem " + uniq());
        UUID lead = lead(admin, "Idempotent Lead", "idem@lead.test");
        UUID eventId = owner.queryForObject("SELECT id FROM integration.outbox_events WHERE aggregate_id = ? AND event_type = 'lead.created'", UUID.class, lead);
        Event e = new Event(eventId, "lead.created", 1, admin.tenantId(), "lead", lead, Instant.now(), "test", admin.userId(), "crm-backend", JsonNodeFactory.instance.objectNode());
        runner.deliver(e);
        runner.deliver(e);                      // broker redelivers
        runner.deliver(e);
        assertThat(get("/api/v1/tasks?leadId=" + lead, admin).body().path("total").asInt()).as("one follow-up task, not three").isEqualTo(1);
        assertThat(get("/api/v1/leads/" + lead + "/history", admin).body().path("assignments").size()).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM integration.processed_events WHERE event_id = ? AND consumer NOT IN ('automation-rules', 'webhooks')", Long.class, eventId)).isEqualTo(1L);
        // the dispatcher publishing the same committed row later does not repeat the work either
        drain();
        assertThat(get("/api/v1/tasks?leadId=" + lead, admin).body().path("total").asInt()).isEqualTo(1);
    }

    @Test
    void roundRobinAssignmentSharesNewLeadsAndRespectsTheTenantSetting() throws Exception {
        broker.down.set(false);
        Session admin = register("RR " + uniq());
        Session s1 = addUser(admin, "Seller A", "SALES_EXEC"), s2 = addUser(admin, "Seller B", "SALES_EXEC");
        // marketing-style capture: a manager creates unassigned leads
        Session mgr = addUser(admin, "Lead Manager", "MARKETING");
        owner.update("UPDATE identity.users SET accepts_leads = false WHERE tenant_id = ? AND id IN (?, ?)", admin.tenantId(), admin.userId(), mgr.userId());
        for (int i = 0; i < 4; i++) post("/api/v1/leads", mgr, Map.of("name", "Capture " + i, "email", "c" + i + "@" + uniq() + ".test"));
        drain();
        long a = owner.queryForObject("SELECT count(*) FROM sales.leads WHERE tenant_id = ? AND owner_id = ?", Long.class, admin.tenantId(), s1.userId());
        long b = owner.queryForObject("SELECT count(*) FROM sales.leads WHERE tenant_id = ? AND owner_id = ?", Long.class, admin.tenantId(), s2.userId());
        assertThat(a).isEqualTo(2L);
        assertThat(b).isEqualTo(2L);
        // administrator switches to manual assignment: new leads stay unassigned
        send(org.springframework.http.HttpMethod.PUT, "/api/v1/settings", admin, Map.of("lead.assignment.mode", "MANUAL"));
        UUID manual = post("/api/v1/leads", mgr, Map.of("name", "Manual One", "email", "m@" + uniq() + ".test")).id();
        drain();
        assertThat(get("/api/v1/leads/" + manual, admin).body().path("ownerId").isNull()).isTrue();
        assertThat(get("/api/v1/leads?unassigned=true", admin).body().path("total").asInt()).isEqualTo(1);
    }

    @Test
    void wonOpportunityStartsTheOnboardingWorkflow() throws Exception {
        broker.down.set(false);
        Session admin = register("Onb " + uniq());
        UUID acc = account(admin, "Onboard Account");
        UUID opp = post("/api/v1/opportunities", admin, Map.of("name", "Onboard Deal", "accountId", acc.toString(), "amount", 5000)).id();
        post("/api/v1/opportunities/" + opp + "/stage", admin, Map.of("stageId", defaultStage(admin, 4).toString()));
        drain();
        assertThat(get("/api/v1/tasks?opportunityId=" + opp, admin).body().path("total").asInt()).isEqualTo(3);
    }

    // ------------------------------------------------------------------ documents
    private static final byte[] PDF = "%PDF-1.4\n1 0 obj<<>>endobj\ntrailer<<>>\n%%EOF".getBytes(StandardCharsets.US_ASCII);

    @Test
    void documentsAreUploadedRetrievedAndProtectedByPermissionAndTenant() throws Exception {
        Session admin = register("Docs " + uniq());
        Session e1 = addUser(admin, "Doc Owner", "SALES_EXEC"), e2 = addUser(admin, "Doc Other", "SALES_EXEC"), agent = addUser(admin, "Doc Agent", "SUPPORT_AGENT");
        Session other = register("Docs Other Tenant " + uniq());
        UUID acc = account(e1, "Docs Account");

        Resp up = upload(e1, "contract.pdf", PDF, "RESTRICTED");
        assertThat(up.status()).as(up.body().toString()).isEqualTo(201);
        assertThat(up.body().has("storageKey")).as("internal path is never exposed").isFalse();
        UUID id = up.id();
        // owner and document.all holders can fetch it, other users and other tenants cannot
        assertThat(get("/api/v1/documents/" + id, e1).status()).isEqualTo(200);
        assertThat(get("/api/v1/documents/" + id, admin).status()).isEqualTo(200);
        assertThat(get("/api/v1/documents/" + id, e2).status()).isEqualTo(404);
        assertThat(get("/api/v1/documents/" + id + "/download", e2).status()).isEqualTo(404);
        assertThat(get("/api/v1/documents/" + id, other).status()).isEqualTo(404);
        assertThat(get("/api/v1/documents", e2).body().path("total").asInt()).isZero();
        var dl = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/documents/" + id + "/download").header("Authorization", "Bearer " + e1.token())).andReturn().getResponse();
        assertThat(dl.getStatus()).isEqualTo(200);
        assertThat(dl.getContentAsByteArray()).isEqualTo(PDF);
        assertThat(dl.getHeader("Content-Disposition")).contains("attachment").contains("contract.pdf");
        assertThat(auditCount(admin.tenantId(), "document.downloaded")).isEqualTo(1L);

        // tenant-visible documents are shared with document readers
        Resp shared = upload(e1, "price-list.pdf", PDF, "TENANT");
        assertThat(get("/api/v1/documents/" + shared.id(), e2).status()).isEqualTo(200);
        assertThat(get("/api/v1/documents/" + shared.id(), agent).status()).isEqualTo(200);
        assertThat(upload(agent, "nope.pdf", PDF, "TENANT").status()).as("support agent cannot upload").isEqualTo(403);
        // versions
        var v2 = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/api/v1/documents")
            .file(new org.springframework.mock.web.MockMultipartFile("file", "contract-v2.pdf", "application/pdf", PDF)).param("parentDocumentId", id.toString())
            .param("accountId", acc.toString()).header("Authorization", "Bearer " + e1.token())).andReturn().getResponse();
        assertThat(v2.getStatus()).isEqualTo(201);
        assertThat(om.readTree(v2.getContentAsByteArray()).path("versionNo").asInt()).isEqualTo(2);
        assertThat(get("/api/v1/documents?accountId=" + acc, e1).body().path("total").asInt()).isEqualTo(1);
        // only the owner (or document.all) can remove
        assertThat(delete("/api/v1/documents/" + shared.id(), e2).status()).isEqualTo(403);
        assertThat(delete("/api/v1/documents/" + shared.id(), e1).status()).isEqualTo(204);
        assertThat(get("/api/v1/documents/" + shared.id(), e1).status()).isEqualTo(404);
    }

    @Test
    void dangerousOrMislabelledFilesAreRejected() throws Exception {
        Session admin = register("Files " + uniq());
        assertThat(upload(admin, "run.exe", "MZ".getBytes(), "RESTRICTED").status()).isEqualTo(422);
        assertThat(upload(admin, "page.html", "<script>alert(1)</script>".getBytes(), "RESTRICTED").status()).isEqualTo(422);
        assertThat(upload(admin, "logo.svg", "<svg onload=alert(1)/>".getBytes(), "RESTRICTED").status()).isEqualTo(422);
        assertThat(upload(admin, "fake.pdf", "this is not a pdf".getBytes(), "RESTRICTED").status()).as("magic bytes must match").isEqualTo(422);
        assertThat(upload(admin, "binary.txt", new byte[] {1, 2, 0, 3}, "RESTRICTED").status()).isEqualTo(422);
        assertThat(upload(admin, "empty.pdf", new byte[0], "RESTRICTED").status()).isEqualTo(422);
        String eicar = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*";
        Resp virus = upload(admin, "eicar.txt", eicar.getBytes(StandardCharsets.US_ASCII), "RESTRICTED");
        assertThat(virus.status()).isEqualTo(422);
        assertThat(virus.text("code")).isEqualTo("MALWARE_DETECTED");
        assertThat(upload(admin, "../../etc/passwd.txt", "root".getBytes(), "RESTRICTED").status()).as("path in file name is neutralised").isEqualTo(201);
        assertThat(upload(null, "a.pdf", PDF, "RESTRICTED").status()).isEqualTo(401);
        byte[] big = new byte[11 * 1024 * 1024];
        System.arraycopy(PDF, 0, big, 0, PDF.length);
        assertThat(upload(admin, "big.pdf", big, "RESTRICTED").status()).isEqualTo(413);
        assertThat(List.of(1)).isNotEmpty();
    }
}
