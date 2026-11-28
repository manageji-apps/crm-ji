package com.crmji.integration;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.GlobalExceptionHandler;
import com.crmji.shared.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Machine access (SRS integration): {@code X-API-Key: crmk_<prefix>_<secret>}. The key is looked up by its public prefix, compared by SHA-256 in constant time and
 * carries only the permissions it was created with (never more than its creator held). A key cannot manage credentials: /auth and /integration paths are refused.
 */
public class ApiKeyFilter extends OncePerRequestFilter {
    public static final String HEADER = "X-API-Key";
    private final JdbcClient jdbc;
    private final ObjectMapper om;
    public ApiKeyFilter(JdbcClient jdbc, ObjectMapper om) { this.jdbc = jdbc; this.om = om; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String key = req.getHeader(HEADER);
        if (key == null || key.isBlank()) { chain.doFilter(req, res); return; }
        String path = req.getRequestURI();
        if (path.startsWith("/api/v1/auth/") || path.startsWith("/api/v1/integration/") || path.startsWith("/api/v1/portal/")) { deny(res, 403, "FORBIDDEN", "API keys cannot use this endpoint"); return; }
        String[] parts = key.split("_", 3);
        if (parts.length != 3 || !parts[0].equals("crmk") || parts[1].length() != 8) { deny(res, 401, "INVALID_API_KEY", "Invalid API key"); return; }
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM integration.resolve_api_key(:p)").param("p", parts[1]).query().listOfRows();
        if (rows.isEmpty() || !same((String) rows.get(0).get("key_hash"), ApiKeys.hash(key))) { deny(res, 401, "INVALID_API_KEY", "Invalid API key"); return; }
        Map<String, Object> k = rows.get(0);
        Timestamp exp = (Timestamp) k.get("expires_at");
        if (exp != null && exp.toInstant().isBefore(Instant.now())) { deny(res, 401, "API_KEY_EXPIRED", "This API key has expired"); return; }
        if (!"ACTIVE".equals(k.get("tenant_status")) || !"ACTIVE".equals(k.get("user_status"))) { deny(res, 403, "KEY_OWNER_INACTIVE", "The account behind this API key is not active"); return; }
        UUID tenant = (UUID) k.get("tenant_id"), runAs = (UUID) k.get("run_as");
        Set<String> perms = strings(k.get("permissions"));
        TenantContext.set(tenant);
        try {
            Map<String, Object> u = jdbc.sql("SELECT full_name FROM identity.users WHERE id = :id").param("id", runAs).query().singleRow();
            jdbc.sql("UPDATE integration.api_keys SET last_used_at = now() WHERE id = :id AND (last_used_at IS NULL OR last_used_at < now() - interval '1 minute')").param("id", k.get("id")).update();
            CrmPrincipal p = new CrmPrincipal(runAs, tenant, null, "api-key:" + parts[1], (String) u.get("full_name"), perms);
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, perms.stream().map(SimpleGrantedAuthority::new).toList()));
            chain.doFilter(req, res);
        } finally { TenantContext.clear(); }
    }

    private static Set<String> strings(Object arr) {
        try { return Set.of((String[]) ((java.sql.Array) arr).getArray()); } catch (java.sql.SQLException e) { throw new IllegalStateException(e); }
    }
    private static boolean same(String a, String b) { return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8)); }

    private void deny(HttpServletResponse res, int status, String code, String msg) throws IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        om.writeValue(res.getOutputStream(), GlobalExceptionHandler.body(status, code, msg, null).getBody());
    }
}
