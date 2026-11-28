package com.crmji.security;

import com.crmji.shared.GlobalExceptionHandler;
import com.crmji.shared.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * After the bearer token is validated, derive the tenant and permissions from server-side membership
 * (identity.users via the token subject). A tenant id sent by the client is never consulted.
 */
public class CrmContextFilter extends OncePerRequestFilter {
    private final JdbcClient jdbc;
    private final ObjectMapper om;
    public CrmContextFilter(JdbcClient jdbc, ObjectMapper om) { this.jdbc = jdbc; this.om = om; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (!(a instanceof JwtAuthenticationToken jwt)) { chain.doFilter(req, res); return; }
        try {
            UUID subject = UUID.fromString(jwt.getToken().getSubject());
            List<Map<String, Object>> m = jdbc.sql("SELECT * FROM identity.resolve_subject(:s)").param("s", subject).query().listOfRows();
            if (m.isEmpty()) { deny(res, 403, "NO_PROFILE", "No CRM profile for this identity"); return; }
            Map<String, Object> row = m.get(0);
            if (!"ACTIVE".equals(row.get("status"))) { deny(res, 403, "USER_INACTIVE", "User is not active"); return; }
            if (!"ACTIVE".equals(row.get("tenant_status"))) { deny(res, 403, "TENANT_SUSPENDED", "Tenant is not active"); return; }
            UUID tenant = (UUID) row.get("tenant_id"), user = (UUID) row.get("user_id");
            TenantContext.set(tenant);
            Map<String, Object> u = jdbc.sql("SELECT email, full_name FROM identity.users WHERE id = :id").param("id", user).query().singleRow();
            Set<String> perms = jdbc.sql("""
                SELECT DISTINCT rp.permission_code FROM identity.user_roles ur
                JOIN identity.role_permissions rp ON rp.role_id = ur.role_id WHERE ur.user_id = :u""")
                .param("u", user).query(String.class).set();
            CrmPrincipal p = new CrmPrincipal(user, tenant, subject, (String) u.get("email"), (String) u.get("full_name"), perms);
            var auth = new UsernamePasswordAuthenticationToken(p, jwt.getToken(),
                perms.stream().map(SimpleGrantedAuthority::new).collect(Collectors.toList()));
            SecurityContextHolder.getContext().setAuthentication(auth);
            chain.doFilter(req, res);
        } catch (IllegalArgumentException e) {
            deny(res, 401, "UNAUTHENTICATED", "Invalid token subject");
        } finally {
            TenantContext.clear();
        }
    }

    private void deny(HttpServletResponse res, int status, String code, String msg) throws IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        om.writeValue(res.getOutputStream(), GlobalExceptionHandler.body(status, code, msg, null).getBody());
    }
}
