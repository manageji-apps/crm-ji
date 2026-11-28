package com.crmji;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Mobile sync: replay-safe uploads, explicit conflicts, final rejections, and a pull limited to what the caller may see. */
class SyncTest extends ApiTestBase {
    private Map<String, Object> op(String type, UUID id, Integer base, Map<String, Object> fields) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("opId", UUID.randomUUID().toString());
        m.put("type", type);
        if (id != null) m.put("id", id.toString());
        if (base != null) m.put("baseVersion", base);
        m.put("fields", fields);
        return m;
    }
    @SafeVarargs private Resp pushOps(Session s, Map<String, Object>... ops) throws Exception { return post("/api/v1/sync/push", s, Map.of("operations", List.of(ops))); }
    private long tasks(Session s) { return owner.queryForObject("SELECT count(*) FROM sales.activities WHERE tenant_id = ? AND type = 'TASK'", Long.class, s.tenantId()); }
    private String status(Resp r, int i) { return r.body().path("results").get(i).path("status").asText(); }

    @Test
    void offlineChangesAreAppliedOnceEvenWhenTheUploadIsRepeated() throws Exception {
        Session admin = register("Sync Once " + uniq());
        Session sam = addUser(admin, "Sam Seller", "SALES_EXEC");
        Map<String, Object> create = op("TASK_CREATE", null, null, Map.of("subject", "Call Acme", "priority", "HIGH", "dueAt", "2027-01-05T10:00:00Z"));
        Resp r1 = pushOps(sam, create);
        assertThat(r1.status()).as(r1.body().toString()).isEqualTo(200);
        assertThat(status(r1, 0)).isEqualTo("APPLIED");
        UUID id = UUID.fromString(r1.body().path("results").get(0).path("record").path("id").asText());
        assertThat(r1.body().path("results").get(0).path("record").path("ownerId").asText()).isEqualTo(sam.userId().toString());
        // the response was lost: the phone sends the same operation again
        Resp r2 = pushOps(sam, create);
        assertThat(r2.body().path("results").get(0).path("replayed").asBoolean()).isTrue();
        assertThat(r2.body().path("results").get(0).path("record").path("id").asText()).isEqualTo(id.toString());
        assertThat(r2.body().path("results").get(0).path("record").path("dueAt").isTextual()).as("a replayed answer has the same shape as the live one").isTrue();
        assertThat(r2.body().path("results").get(0).path("record").path("dueAt").asText()).isEqualTo(r1.body().path("results").get(0).path("record").path("dueAt").asText());
        assertThat(tasks(admin)).as("not created twice").isEqualTo(1);

        int v = r1.body().path("results").get(0).path("record").path("version").asInt();
        Resp upd = pushOps(sam, op("TASK_UPDATE", id, v, Map.of("subject", "Call Acme about renewal")));
        assertThat(status(upd, 0)).isEqualTo("APPLIED");
        int v2 = upd.body().path("results").get(0).path("record").path("version").asInt();
        assertThat(v2).isEqualTo(v + 1);
        Resp done = pushOps(sam, op("TASK_COMPLETE", id, v2, Map.of("outcome", "Renewal agreed")));
        assertThat(done.body().path("results").get(0).path("record").path("status").asText()).isEqualTo("COMPLETED");
        assertThat(get("/api/v1/tasks/" + id, sam).text("outcome")).isEqualTo("Renewal agreed");
        assertThat(auditCount(admin.tenantId(), "tasks.created")).isEqualTo(1);
        Resp batch = pushOps(sam, op("TASK_CREATE", null, null, Map.of("subject", "One")), op("TASK_CREATE", null, null, Map.of("subject", "Two")));
        assertThat(batch.body().path("results")).hasSize(2);
        assertThat(tasks(admin)).isEqualTo(3);
    }

    @Test
    void aChangeMadeOnAStaleVersionIsAConflictAndNothingIsOverwritten() throws Exception {
        Session admin = register("Sync Conflict " + uniq());
        Session sam = addUser(admin, "Sam Seller", "SALES_EXEC");
        Resp t = post("/api/v1/tasks", sam, Map.of("subject", "Send proposal"));
        int v = t.body().path("version").asInt();
        // meanwhile, on the web, the task is edited
        assertThat(patch("/api/v1/tasks/" + t.id(), sam, Map.of("subject", "Send revised proposal", "version", v)).status()).isEqualTo(200);
        // the phone (offline since before that edit) changes the same task
        Resp c = pushOps(sam, op("TASK_UPDATE", t.id(), v, Map.of("description", "from the phone")));
        var res = c.body().path("results").get(0);
        assertThat(res.path("status").asText()).isEqualTo("CONFLICT");
        assertThat(res.path("server").path("subject").asText()).as("the server version is returned so the user can choose").isEqualTo("Send revised proposal");
        assertThat(get("/api/v1/tasks/" + t.id(), sam).body().path("description").isNull()).as("the phone change was not applied").isTrue();
        // "keep mine" is an explicit new operation against the version the user has now seen
        int sv = res.path("server").path("version").asInt();
        Resp mine = pushOps(sam, op("TASK_UPDATE", t.id(), sv, Map.of("description", "from the phone")));
        assertThat(status(mine, 0)).isEqualTo("APPLIED");
        assertThat(get("/api/v1/tasks/" + t.id(), sam).text("description")).isEqualTo("from the phone");
        // completing a task somebody already completed is harmless
        Resp t2 = post("/api/v1/tasks", sam, Map.of("subject", "Already done"));
        post("/api/v1/tasks/" + t2.id() + "/complete", sam, Map.of("outcome", "web"));
        Resp dup = pushOps(sam, op("TASK_COMPLETE", t2.id(), t2.body().path("version").asInt(), Map.of("outcome", "phone")));
        assertThat(status(dup, 0)).isEqualTo("APPLIED");
        assertThat(dup.body().path("results").get(0).path("note").asText()).contains("already completed");
        assertThat(get("/api/v1/tasks/" + t2.id(), sam).text("outcome")).as("the earlier outcome stays").isEqualTo("web");
    }

    @Test
    void invalidOrForbiddenChangesAreRejectedForGoodAndOthersTasksAreOffLimits() throws Exception {
        Session admin = register("Sync Reject " + uniq());
        Session sam = addUser(admin, "Sam Seller", "SALES_EXEC");
        Session sue = addUser(admin, "Sue Seller", "SALES_EXEC");
        Resp mine = post("/api/v1/tasks", sam, Map.of("subject", "Private"));
        Resp bad = pushOps(sam, op("TASK_CREATE", null, null, Map.of("subject", "")));
        assertThat(status(bad, 0)).isEqualTo("REJECTED");
        assertThat(bad.body().path("results").get(0).path("code").asText()).isEqualTo("VALIDATION_FAILED");
        Resp other = pushOps(sue, op("TASK_UPDATE", mine.id(), 1, Map.of("subject", "hijack")));
        assertThat(status(other, 0)).isEqualTo("REJECTED");
        assertThat(other.body().path("results").get(0).path("code").asText()).isEqualTo("NOT_FOUND");
        assertThat(get("/api/v1/tasks/" + mine.id(), sam).text("subject")).isEqualTo("Private");
        assertThat(status(pushOps(sam, op("TASK_DELETE_ALL", null, null, Map.of())), 0)).isEqualTo("REJECTED");
        assertThat(pushOps(sam, op("TASK_UPDATE", mine.id(), null, Map.of("subject", "x"))).body().path("results").get(0).path("code").asText()).isEqualTo("VALIDATION_FAILED");
        // a rejection is final: the same operation id gives the same answer, it is not retried
        Map<String, Object> o = op("TASK_CREATE", null, null, Map.of("subject", ""));
        pushOps(sam, o);
        assertThat(pushOps(sam, o).body().path("results").get(0).path("replayed").asBoolean()).isTrue();
        // another user cannot reuse a known operation id to read or block someone else's result
        Map<String, Object> shared = op("TASK_CREATE", null, null, Map.of("subject", "Sue task"));
        pushOps(sam, shared);
        Resp sues = pushOps(sue, shared);
        assertThat(sues.body().path("results").get(0).path("replayed").isMissingNode()).isTrue();
        assertThat(sues.body().path("results").get(0).path("record").path("ownerId").asText()).isEqualTo(sue.userId().toString());
        assertThat(post("/api/v1/sync/push", sam, Map.of("operations", List.of())).status()).isEqualTo(400);
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 101; i++) many.add(op("TASK_CREATE", null, null, Map.of("subject", "n" + i)));
        assertThat(post("/api/v1/sync/push", sam, Map.of("operations", many)).status()).isEqualTo(400);
        assertThat(send(org.springframework.http.HttpMethod.POST, "/api/v1/sync/push", null, Map.of("operations", List.of())).status()).isEqualTo(401);
    }

    @Test
    void pullGivesOnlyTheCallersOwnTasksAndLeadsTheyMaySee() throws Exception {
        Session admin = register("Sync Pull " + uniq());
        Session sam = addUser(admin, "Sam Seller", "SALES_EXEC");
        Session sue = addUser(admin, "Sue Seller", "SALES_EXEC");
        Session agent = addUser(admin, "Ann Agent", "SUPPORT_AGENT");
        post("/api/v1/tasks", sam, Map.of("subject", "Sam open"));
        Resp done = post("/api/v1/tasks", sam, Map.of("subject", "Sam done"));
        post("/api/v1/tasks/" + done.id() + "/complete", sam, Map.of());
        post("/api/v1/tasks", sue, Map.of("subject", "Sue private"));
        lead(sam, "Sam Lead", "samlead@x.test");
        lead(sue, "Sue Lead", "suelead@x.test");
        Resp p = get("/api/v1/sync/pull", sam);
        assertThat(p.status()).isEqualTo(200);
        assertThat(p.body().path("tasks").toString()).contains("Sam open", "Sam done").doesNotContain("Sue private");
        assertThat(p.body().path("leads").toString()).contains("Sam Lead").doesNotContain("Sue Lead");
        assertThat(p.body().path("retentionDays").asInt()).isEqualTo(7);
        assertThat(p.body().path("user").path("id").asText()).isEqualTo(sam.userId().toString());
        assertThat(get("/api/v1/sync/pull", agent).body().has("leads")).as("no lead access, no leads on the device").isFalse();
        assertThat(get("/api/v1/sync/pull", null).status()).isEqualTo(401);
    }
}
