package com.crmji.integration;

import com.crmji.shared.Rows;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.postgresql.util.PGobject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Queues a delivery for every active webhook that subscribes to an event (consumer side, behind the idempotency guard) and sends queued deliveries
 * (worker side). Each request is signed: {@code X-CRM-Signature: t=<unix>,v1=<hex HMAC-SHA256 of "t.body" with the webhook secret>}. Failures retry with
 * exponential back-off (60 s, 2 min, 4 min ... capped at 6 h); a webhook is switched off after 25 consecutive failures.
 */
@Component
public class WebhookDispatcher implements EventConsumer {
    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);
    private final JdbcClient jdbc;
    private final boolean enabled, allowPrivate;
    private final int maxAttempts;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();

    public WebhookDispatcher(JdbcClient jdbc, @Value("${crm.webhooks.enabled:true}") boolean enabled, @Value("${crm.webhooks.allow-private:false}") boolean allowPrivate,
                             @Value("${crm.webhooks.max-attempts:6}") int maxAttempts) {
        this.jdbc = jdbc; this.enabled = enabled; this.allowPrivate = allowPrivate; this.maxAttempts = maxAttempts;
    }

    @Override public String name() { return "webhooks"; }
    @Override public boolean handles(String type) { return !type.startsWith("webhook."); }
    @Override public void handle(Event e) {
        for (Map<String, Object> w : jdbc.sql("SELECT id, events FROM integration.webhooks WHERE active").query().listOfRows()) {
            String[] subs;
            try { subs = (String[]) ((java.sql.Array) w.get("events")).getArray(); } catch (Exception ex) { continue; }
            if (!matches(subs, e.eventType())) continue;
            jdbc.sql("""
                INSERT INTO integration.webhook_deliveries (tenant_id, webhook_id, event_id, event_type, payload) VALUES (:t, :w, :e, :ty, CAST(:p AS jsonb)) ON CONFLICT DO NOTHING""")
                .param("t", e.tenantId()).param("w", w.get("id")).param("e", e.eventId()).param("ty", e.eventType())
                .param("p", Rows.json(envelope(e.eventId(), e.eventType(), e.occurredAt(), e.tenantId(), e.aggregateType(), e.aggregateId(), e.data()))).update();
        }
    }
    static boolean matches(String[] subs, String type) {
        for (String s : subs) if (s.equals("*") || s.equals(type) || (s.endsWith(".*") && type.startsWith(s.substring(0, s.length() - 1)))) return true;
        return false;
    }
    static Map<String, Object> envelope(UUID id, String type, Instant at, UUID tenant, String aggType, UUID aggId, Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("type", type); m.put("occurredAt", at.toString()); m.put("tenantId", tenant);
        m.put("aggregate", Map.of("type", String.valueOf(aggType), "id", String.valueOf(aggId))); m.put("data", data);
        return m;
    }

    @Scheduled(fixedDelayString = "${crm.webhooks.poll-ms:2000}")
    void tick() { if (enabled) sendDue(); }

    /** @return number of deliveries the receiver accepted (2xx) */
    public int sendDue() {
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM integration.claim_webhook_deliveries(25)").query().listOfRows();
        int ok = 0;
        for (Map<String, Object> r : rows) {
            UUID id = (UUID) r.get("id");
            boolean done = false;
            Integer status = null;
            String err = null;
            try {
                IntegrationService.validateUrl((String) r.get("url"), allowPrivate);   // re-checked at send time: DNS can change after the URL was saved
                String body = r.get("payload") instanceof PGobject g ? g.getValue() : String.valueOf(r.get("payload"));
                long ts = Instant.now().getEpochSecond();
                HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create((String) r.get("url"))).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json").header("User-Agent", "CRM-Ji-Webhooks/1")
                    .header("X-CRM-Event", (String) r.get("event_type")).header("X-CRM-Delivery", id.toString())
                    .header("X-CRM-Signature", "t=" + ts + ",v1=" + sign((String) r.get("secret"), ts, body))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
                status = res.statusCode();
                done = status / 100 == 2;
                if (!done) err = "receiver answered HTTP " + status;
            } catch (Exception ex) {
                err = ex instanceof com.crmji.shared.ApiException api && !api.details.isEmpty() ? api.details.get(0).get("message") : ex instanceof com.crmji.shared.ApiException ? ex.getMessage() : ex.getClass().getSimpleName() + ": " + ex.getMessage();
                log.info("webhook delivery {} failed: {}", id, err);
            }
            jdbc.sql("SELECT integration.finish_webhook_delivery(:id, :ok, :st, :err, :m)").param("id", id).param("ok", done).param("st", status).param("err", err).param("m", maxAttempts).query().listOfRows();
            if (done) ok++;
        }
        return ok;
    }

    public static String sign(String secret, long ts, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal((ts + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
