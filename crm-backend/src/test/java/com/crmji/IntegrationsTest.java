package com.crmji;

import com.crmji.integration.OutboxDispatcher;
import com.crmji.integration.WebhookDispatcher;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import static org.assertj.core.api.Assertions.assertThat;

/** Machine access: API keys and signed, retried webhooks. */
class IntegrationsTest extends ApiTestBase {
    @Autowired OutboxDispatcher outbox;
    @Autowired WebhookDispatcher webhooks;

    private void pump() { for (int i = 0; i < 40; i++) { owner.update("UPDATE integration.outbox_events SET next_attempt_at = now() WHERE status = 'PENDING'"); outbox.dispatchOnce(); } }
    private Resp withKey(String path, String key) throws Exception { return exec(MockMvcRequestBuilders.get(path).header("X-API-Key", key)); }

    @Test
    void apiKeysAuthenticateWithTheirOwnPermissionsOnly() throws Exception {
        Session admin = register("Keys " + uniq());
        Resp bad = post("/api/v1/integration/api-keys", admin, Map.of("name", "x", "permissions", List.of("tenant.admin")));
        assertThat(bad.status()).as("an admin key cannot be minted").isEqualTo(422);
        Resp k = post("/api/v1/integration/api-keys", admin, Map.of("name", "Reader " + uniq(), "permissions", List.of("lead.read", "account.read")));
        assertThat(k.status()).as(k.body().toString()).isEqualTo(201);
        String key = k.text("key");
        assertThat(key).startsWith("crmk_");
        assertThat(get("/api/v1/integration/api-keys", admin).body().toString()).as("the secret is never listed again").doesNotContain(key);
        assertThat(withKey("/api/v1/leads", key).status()).isEqualTo(200);
        assertThat(exec(MockMvcRequestBuilders.post("/api/v1/leads").header("X-API-Key", key).contentType("application/json").content("{\"name\":\"Nope\"}")).status())
            .as("no lead.write on this key").isEqualTo(403);
        assertThat(withKey("/api/v1/integration/api-keys", key).status()).as("keys cannot manage keys").isEqualTo(403);
        assertThat(withKey("/api/v1/leads", key.substring(0, key.length() - 2) + "xx").status()).as("wrong secret").isEqualTo(401);
        // a user without the permission cannot hand out what they do not hold
        Session rep = addUser(admin, "Rita Rep", "SALES_EXEC");
        assertThat(post("/api/v1/integration/api-keys", rep, Map.of("name", "r", "permissions", List.of("lead.read"))).status()).as("needs integration.manage").isEqualTo(403);
        // revocation is immediate
        UUID id = UUID.fromString(k.text("id"));
        assertThat(delete("/api/v1/integration/api-keys/" + id, admin).status()).isEqualTo(204);
        assertThat(withKey("/api/v1/leads", key).status()).isEqualTo(401);
        assertThat(auditCount(admin.tenantId(), "api_key.created")).isEqualTo(1);
    }

    @Test
    void expiredKeysAreRefused() throws Exception {
        Session admin = register("KeyExp " + uniq());
        Resp k = post("/api/v1/integration/api-keys", admin, Map.of("name", "Short", "permissions", List.of("lead.read")));
        owner.update("UPDATE integration.api_keys SET expires_at = now() - interval '1 minute' WHERE id = ?::uuid", k.text("id"));
        assertThat(withKey("/api/v1/leads", k.text("key")).status()).isEqualTo(401);
    }

    @Test
    void webhooksAreSignedRetriedAndTenantScoped() throws Exception {
        List<String[]> received = new CopyOnWriteArrayList<>();
        AtomicInteger failFirst = new AtomicInteger(1);
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/hook", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(new String[] {ex.getRequestHeaders().getFirst("X-CRM-Signature"), body, ex.getRequestHeaders().getFirst("X-CRM-Event")});
            boolean fail = failFirst.getAndDecrement() > 0;
            ex.sendResponseHeaders(fail ? 500 : 200, -1); ex.close();
        });
        srv.start();
        try {
            Session a = register("HookA " + uniq()), b = register("HookB " + uniq());
            String url = "http://127.0.0.1:" + srv.getAddress().getPort() + "/hook";
            assertThat(post("/api/v1/integration/webhooks", a, Map.of("name", "bad", "url", "ftp://x/y")).status()).isEqualTo(422);
            assertThat(post("/api/v1/integration/webhooks", a, Map.of("name", "bad", "url", url, "events", List.of("Not An Event"))).status()).isEqualTo(422);
            Resp h = post("/api/v1/integration/webhooks", a, Map.of("name", "Leads", "url", url, "events", List.of("lead.created")));
            assertThat(h.status()).as(h.body().toString()).isEqualTo(201);
            String secret = h.text("secret");
            assertThat(get("/api/v1/integration/webhooks", a).body().toString()).doesNotContain(secret);
            // a webhook in the other tenant must never see this tenant's events
            post("/api/v1/integration/webhooks", b, Map.of("name", "Other", "url", url));
            UUID leadId = lead(a, "Hooked Lead", "hooked@example.com");
            account(a, "Not subscribed " + uniq());
            pump();
            List<Map<String, Object>> rows = owner.queryForList("SELECT * FROM integration.webhook_deliveries WHERE tenant_id = ?::uuid", a.tenantId().toString());
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0).get("event_type")).isEqualTo("lead.created");
            assertThat(owner.queryForObject("SELECT count(*) FROM integration.webhook_deliveries WHERE tenant_id = ?::uuid AND event_type = 'lead.created'", Integer.class, b.tenantId().toString()))
                .as("tenant B has no lead events").isZero();

            assertThat(webhooks.sendDue()).as("first attempt is answered with HTTP 500").isZero();
            assertThat(owner.queryForObject("SELECT status FROM integration.webhook_deliveries WHERE tenant_id = ?::uuid", String.class, a.tenantId().toString())).isEqualTo("PENDING");
            assertThat(webhooks.sendDue()).as("back-off: not due yet").isZero();
            owner.update("UPDATE integration.webhook_deliveries SET next_attempt_at = now()");
            assertThat(webhooks.sendDue()).isEqualTo(1);
            assertThat(owner.queryForObject("SELECT status FROM integration.webhook_deliveries WHERE tenant_id = ?::uuid", String.class, a.tenantId().toString())).isEqualTo("DELIVERED");

            String[] last = received.get(received.size() - 1);
            assertThat(last[2]).isEqualTo("lead.created");
            assertThat(last[1]).contains(leadId.toString());
            String sig = last[0];
            long ts = Long.parseLong(sig.substring(2, sig.indexOf(',')));
            assertThat(sig.substring(sig.indexOf("v1=") + 3)).as("HMAC over t.body with the secret").isEqualTo(WebhookDispatcher.sign(secret, ts, last[1]));
            assertThat(get("/api/v1/integration/webhooks/" + h.id() + "/deliveries", a).body()).hasSize(1);

            // ping and redelivery
            assertThat(post("/api/v1/integration/webhooks/" + h.id() + "/ping", a, Map.of()).status()).isEqualTo(200);
            assertThat(webhooks.sendDue()).isEqualTo(1);
            UUID del = UUID.fromString(get("/api/v1/integration/webhooks/" + h.id() + "/deliveries", a).body().get(0).path("id").asText());
            assertThat(post("/api/v1/integration/deliveries/" + del + "/redeliver", a, Map.of()).status()).isEqualTo(200);
            assertThat(webhooks.sendDue()).isEqualTo(1);
            // tenant B cannot see or redeliver tenant A's deliveries
            assertThat(post("/api/v1/integration/deliveries/" + del + "/redeliver", b, Map.of()).status()).isEqualTo(409);
        } finally { srv.stop(0); }
    }

    @Test
    void privateTargetsAreRefusedUnlessDevelopmentAllowsThem() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> com.crmji.integration.IntegrationService.validateUrl("https://127.0.0.1/x", false)).satisfies(e -> assertThat(((com.crmji.shared.ApiException) e).details.toString()).contains("internal"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> com.crmji.integration.IntegrationService.validateUrl("https://169.254.169.254/latest", false)).satisfies(e -> assertThat(((com.crmji.shared.ApiException) e).details.toString()).contains("internal"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> com.crmji.integration.IntegrationService.validateUrl("http://example.com/x", false)).satisfies(e -> assertThat(((com.crmji.shared.ApiException) e).details.toString()).contains("https"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> com.crmji.integration.IntegrationService.validateUrl("https://user:pw@example.com/x", false)).satisfies(e -> assertThat(((com.crmji.shared.ApiException) e).details.toString()).contains("credentials"));
    }
}
