package com.crmji.audit;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.CorrelationIdFilter;
import com.crmji.shared.Rows;
import com.crmji.shared.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Append-only audit trail (SRS 10.2). Written in the caller's transaction so a change and its audit record commit together. */
@Service
public class AuditService {
    private final JdbcClient jdbc;
    public AuditService(JdbcClient jdbc) { this.jdbc = jdbc; }

    public void record(String action, String entityType, Object entityId, Object before, Object after) {
        write(TenantContext.get(), actorId(), actorLabel(), action, entityType, entityId, "SUCCESS", before, after, null);
    }
    public void record(String action, String entityType, Object entityId, Map<String, Object> details) {
        write(TenantContext.get(), actorId(), actorLabel(), action, entityType, entityId, "SUCCESS", null, null, details);
    }
    /** For events with an explicit tenant/actor (login, rejected requests). */
    public void write(UUID tenant, UUID actor, String label, String action, String entityType, Object entityId,
                      String outcome, Object before, Object after, Map<String, Object> details) {
        UUID prev = TenantContext.get();
        TenantContext.set(tenant);
        try {
            jdbc.sql("""
                INSERT INTO audit.audit_logs (tenant_id, actor_id, actor_label, action, entity_type, entity_id, outcome,
                                              correlation_id, source_ip, before, after, details)
                VALUES (:t, :a, :l, :act, :et, :eid, :o, :c, :ip, CAST(:b AS jsonb), CAST(:af AS jsonb), CAST(:d AS jsonb))""")
                .param("t", tenant).param("a", actor).param("l", label).param("act", action).param("et", entityType)
                .param("eid", entityId == null ? null : entityId.toString()).param("o", outcome)
                .param("c", CorrelationIdFilter.current()).param("ip", ip())
                .param("b", before == null ? null : Rows.json(before)).param("af", after == null ? null : Rows.json(after))
                .param("d", details == null ? null : Rows.json(details)).update();
        } finally { TenantContext.set(prev); }
    }
    private static UUID actorId() { CrmPrincipal p = CrmPrincipal.current(); return p == null ? null : p.userId(); }
    private static String actorLabel() { CrmPrincipal p = CrmPrincipal.current(); return p == null ? null : p.email(); }
    private static String ip() {
        RequestAttributes ra = RequestContextHolder.getRequestAttributes();
        if (ra instanceof ServletRequestAttributes s) { HttpServletRequest r = s.getRequest(); return r.getRemoteAddr(); }
        return null;
    }
}
