package com.crmji.integration;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import com.crmji.shared.TenantContext;
import java.net.InetAddress;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** API keys and outbound webhooks (management side). Delivery lives in {@link WebhookDispatcher}. */
@Service
public class IntegrationService {
    public record KeyIn(String name, List<String> permissions, Instant expiresAt) {}
    public record HookIn(String name, String url, List<String> events, Boolean active) {}
    static final Pattern EVENT_PATTERN = Pattern.compile("^(\\*|[a-z_]+(\\.[a-z_]+)*(\\.\\*)?)$");

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final boolean allowPrivate;
    public IntegrationService(JdbcClient jdbc, AuditService audit, @Value("${crm.webhooks.allow-private:false}") boolean allowPrivate) {
        this.jdbc = jdbc; this.audit = audit; this.allowPrivate = allowPrivate;
    }
    private static CrmPrincipal admin() { CrmPrincipal p = CrmPrincipal.require(); p.need("integration.manage"); return p; }

    // ------------------------------------------------------------------ API keys
    @Transactional
    public Map<String, Object> createKey(KeyIn in) {
        CrmPrincipal p = admin();
        if (p.subject() == null) throw ApiException.forbidden("An API key cannot create API keys");
        String name = clean(in.name(), "name", 100);
        List<String> perms = in.permissions() == null ? List.of() : in.permissions().stream().distinct().toList();
        if (perms.isEmpty()) throw ApiException.invalid("permissions", "choose at least one permission for the key");
        for (String x : perms) {
            if (x.equals("tenant.admin") || x.equals("integration.manage")) throw ApiException.invalid("permissions", x + " cannot be given to an API key");
            if (!p.has(x)) throw ApiException.invalid("permissions", "you cannot grant " + x + " because you do not hold it yourself");
        }
        if (in.expiresAt() != null && in.expiresAt().isBefore(Instant.now())) throw ApiException.invalid("expiresAt", "must be in the future");
        String prefix = ApiKeys.newPrefix(), key = "crmk_" + prefix + "_" + ApiKeys.newSecret(32);
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("""
                INSERT INTO integration.api_keys (id, tenant_id, name, key_prefix, key_hash, permissions, expires_at, run_as, created_by, updated_by)
                VALUES (:id, platform.current_tenant(), :n, :p, :h, :perm, :e, :me, :me, :me)""")
                .param("id", id).param("n", name).param("p", prefix).param("h", ApiKeys.hash(key)).param("perm", perms.toArray(new String[0]))
                .param("e", in.expiresAt() == null ? null : java.sql.Timestamp.from(in.expiresAt())).param("me", p.userId()).update();
        } catch (org.springframework.dao.DuplicateKeyException e) { throw ApiException.conflict("DUPLICATE", "An API key with this name already exists"); }
        audit.record("api_key.created", "api_key", id, Map.of("name", name, "permissions", perms));
        Map<String, Object> out = new LinkedHashMap<>(getKey(id));
        out.put("key", key);   // the only time the full key is ever shown
        return out;
    }
    @Transactional(readOnly = true)
    public List<Map<String, Object>> listKeys() {
        admin();
        return Rows.api(jdbc.sql("SELECT id, name, key_prefix, permissions, active, expires_at, last_used_at, created_at FROM integration.api_keys ORDER BY created_at DESC").query().listOfRows());
    }
    private Map<String, Object> getKey(UUID id) {
        return Rows.api(jdbc.sql("SELECT id, name, key_prefix, permissions, active, expires_at, last_used_at, created_at FROM integration.api_keys WHERE id = :id").param("id", id).query().singleRow());
    }
    @Transactional
    public void revokeKey(UUID id) {
        admin();
        if (jdbc.sql("UPDATE integration.api_keys SET active = false, updated_at = now() WHERE id = :id").param("id", id).update() == 0) throw ApiException.notFound("API key");
        audit.record("api_key.revoked", "api_key", id, Map.of());
    }

    // ------------------------------------------------------------------ webhooks
    @Transactional
    public Map<String, Object> createHook(HookIn in) {
        CrmPrincipal p = admin();
        String name = clean(in.name(), "name", 100);
        String url = checkUrl(in.url());
        List<String> events = events(in.events());
        UUID id = UUID.randomUUID();
        String secret = "whsec_" + ApiKeys.newSecret(24);
        try {
            jdbc.sql("""
                INSERT INTO integration.webhooks (id, tenant_id, name, url, secret, events, created_by, updated_by)
                VALUES (:id, platform.current_tenant(), :n, :u, :s, :e, :me, :me)""")
                .param("id", id).param("n", name).param("u", url).param("s", secret).param("e", events.toArray(new String[0])).param("me", p.userId()).update();
        } catch (org.springframework.dao.DuplicateKeyException e) { throw ApiException.conflict("DUPLICATE", "A webhook with this name already exists"); }
        audit.record("webhook.created", "webhook", id, Map.of("name", name, "url", url));
        Map<String, Object> out = new LinkedHashMap<>(hook(id));
        out.put("secret", secret);   // shown once; receivers verify X-CRM-Signature with it
        return out;
    }
    @Transactional(readOnly = true)
    public List<Map<String, Object>> listHooks() {
        admin();
        return Rows.api(jdbc.sql("SELECT id, name, url, events, active, consecutive_failures, disabled_reason, created_at FROM integration.webhooks ORDER BY name").query().listOfRows());
    }
    private Map<String, Object> hook(UUID id) {
        return Rows.api(jdbc.sql("SELECT id, name, url, events, active, consecutive_failures, disabled_reason, created_at FROM integration.webhooks WHERE id = :id").param("id", id).query().listOfRows()
            .stream().findFirst().orElseThrow(() -> ApiException.notFound("Webhook")));
    }
    @Transactional
    public Map<String, Object> updateHook(UUID id, HookIn in) {
        admin(); hook(id);
        if (in.url() != null) jdbc.sql("UPDATE integration.webhooks SET url = :u WHERE id = :id").param("u", checkUrl(in.url())).param("id", id).update();
        if (in.events() != null) jdbc.sql("UPDATE integration.webhooks SET events = :e WHERE id = :id").param("e", events(in.events()).toArray(new String[0])).param("id", id).update();
        if (in.name() != null) jdbc.sql("UPDATE integration.webhooks SET name = :n WHERE id = :id").param("n", clean(in.name(), "name", 100)).param("id", id).update();
        if (in.active() != null) jdbc.sql("""
            UPDATE integration.webhooks SET active = :a, consecutive_failures = CASE WHEN :a THEN 0 ELSE consecutive_failures END,
              disabled_reason = CASE WHEN :a THEN NULL ELSE disabled_reason END WHERE id = :id""").param("a", in.active()).param("id", id).update();
        jdbc.sql("UPDATE integration.webhooks SET updated_at = now(), version = version + 1 WHERE id = :id").param("id", id).update();
        audit.record("webhook.updated", "webhook", id, Map.of());
        return hook(id);
    }
    @Transactional
    public void deleteHook(UUID id) {
        admin();
        if (jdbc.sql("DELETE FROM integration.webhooks WHERE id = :id").param("id", id).update() == 0) throw ApiException.notFound("Webhook");
        audit.record("webhook.deleted", "webhook", id, Map.of());
    }
    @Transactional(readOnly = true)
    public List<Map<String, Object>> deliveries(UUID hookId, String status) {
        admin();
        return Rows.api(jdbc.sql("""
            SELECT id, webhook_id, event_id, event_type, status, attempts, next_attempt_at, response_status, error, created_at, delivered_at FROM integration.webhook_deliveries
            WHERE webhook_id = :w AND (CAST(:s AS text) IS NULL OR status = CAST(:s AS text)) ORDER BY created_at DESC LIMIT 100""").param("w", hookId).param("s", status).query().listOfRows());
    }
    /** Queues a synthetic event so an integrator can test the endpoint and signature check. */
    @Transactional
    public Map<String, Object> ping(UUID hookId) {
        admin(); hook(hookId);
        UUID evt = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO integration.webhook_deliveries (tenant_id, webhook_id, event_id, event_type, payload) VALUES (platform.current_tenant(), :w, :e, 'webhook.ping', CAST(:p AS jsonb))""")
            .param("w", hookId).param("e", evt).param("p", Rows.json(WebhookDispatcher.envelope(evt, "webhook.ping", Instant.now(), TenantContext.require(), "webhook", hookId, Map.of("message", "ping")))).update();
        return Map.of("queued", true, "eventId", evt);
    }
    @Transactional
    public Map<String, Object> redeliver(UUID deliveryId) {
        admin();
        int n = jdbc.sql("UPDATE integration.webhook_deliveries SET status = 'PENDING', attempts = 0, next_attempt_at = now(), error = NULL WHERE id = :id AND status IN ('FAILED','DELIVERED')").param("id", deliveryId).update();
        if (n == 0) throw ApiException.conflict("NOT_REDELIVERABLE", "Only finished deliveries can be sent again");
        audit.record("webhook.redelivered", "webhook_delivery", deliveryId, Map.of());
        return Map.of("queued", true);
    }

    // ------------------------------------------------------------------ validation
    private static String clean(String v, String field, int max) {
        if (v == null || v.isBlank()) throw ApiException.invalid(field, "is required");
        if (v.trim().length() > max) throw ApiException.invalid(field, "is too long");
        return v.trim();
    }
    private static List<String> events(List<String> in) {
        List<String> out = in == null || in.isEmpty() ? List.of("*") : new ArrayList<>(in.stream().map(String::trim).distinct().toList());
        for (String e : out) if (!EVENT_PATTERN.matcher(e).matches()) throw ApiException.invalid("events", "'" + e + "' is not an event name; use e.g. lead.created, lead.* or *");
        return out;
    }
    String checkUrl(String raw) { return validateUrl(raw, allowPrivate); }

    /** Webhook targets must be http(s) and, unless explicitly allowed for development, must not resolve to internal addresses (SSRF). */
    public static String validateUrl(String raw, boolean allowPrivate) {
        if (raw == null || raw.isBlank()) throw ApiException.invalid("url", "is required");
        URI u;
        try { u = URI.create(raw.trim()); } catch (IllegalArgumentException e) { throw ApiException.invalid("url", "is not a valid URL"); }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        if (!Set.of("https", "http").contains(scheme) || u.getHost() == null || u.getUserInfo() != null) throw ApiException.invalid("url", "must be an http(s) URL without credentials");
        if (!allowPrivate) {
            if (!scheme.equals("https")) throw ApiException.invalid("url", "must use https");
            try {
                for (InetAddress a : InetAddress.getAllByName(u.getHost()))
                    if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress() || isUniqueLocal(a))
                        throw ApiException.invalid("url", "must not point to an internal or private address");
            } catch (java.net.UnknownHostException e) { throw ApiException.invalid("url", "host cannot be resolved"); }
        }
        return u.toString();
    }
    private static boolean isUniqueLocal(InetAddress a) { byte[] b = a.getAddress(); return b.length == 16 && (b[0] & 0xfe) == 0xfc; }
}
