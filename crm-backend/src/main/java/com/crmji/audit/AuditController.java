package com.crmji.audit;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Read access to the audit trail (SRS 10.2). There is deliberately no write, update or delete endpoint. */
@RestController
@RequestMapping("/api/v1/audit-logs")
public class AuditController {
    private final JdbcClient jdbc;
    private final AuditService audit;
    public AuditController(JdbcClient jdbc, AuditService audit) { this.jdbc = jdbc; this.audit = audit; }

    @GetMapping
    @Transactional
    public Map<String, Object> list(@RequestParam(required = false) String entityType, @RequestParam(required = false) String entityId,
                                    @RequestParam(required = false) String action, @RequestParam(required = false) UUID actorId,
                                    @RequestParam(required = false) String outcome, @RequestParam(required = false) String from,
                                    @RequestParam(required = false) String to, @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        CrmPrincipal.require().need("audit.read");
        size = Math.min(200, Math.max(1, size)); page = Math.max(0, page);
        String where = """
             WHERE (CAST(:et AS text) IS NULL OR entity_type = CAST(:et AS text)) AND (CAST(:eid AS text) IS NULL OR entity_id = CAST(:eid AS text))
               AND (CAST(:act AS text) IS NULL OR action LIKE CAST(:act AS text)) AND (CAST(:actor AS uuid) IS NULL OR actor_id = CAST(:actor AS uuid))
               AND (CAST(:oc AS text) IS NULL OR outcome = CAST(:oc AS text))
               AND (CAST(:f AS timestamptz) IS NULL OR occurred_at >= CAST(:f AS timestamptz)) AND (CAST(:t AS timestamptz) IS NULL OR occurred_at < CAST(:t AS timestamptz))""";
        String actLike = action == null ? null : action.replace("%", "").replace("_", "\\_") + (action.endsWith("*") ? "" : "");
        if (actLike != null && actLike.endsWith("*")) actLike = actLike.substring(0, actLike.length() - 1) + "%";
        OffsetDateTime f = ts(from, false), t = ts(to, true);
        var args = new java.util.HashMap<String, Object>();
        args.put("et", entityType); args.put("eid", entityId); args.put("act", actLike); args.put("actor", actorId); args.put("oc", outcome); args.put("f", f); args.put("t", t);
        long total = jdbc.sql("SELECT count(*) FROM audit.audit_logs " + where).params(args).query(Long.class).single();
        args.put("l", size); args.put("o", (long) page * size);
        var rows = jdbc.sql("SELECT * FROM audit.audit_logs " + where + " ORDER BY occurred_at DESC, id DESC LIMIT :l OFFSET :o").params(args).query().listOfRows();
        audit.record("audit.viewed", "audit", null, Map.of("filters", args.keySet().stream().filter(k -> args.get(k) != null && !k.equals("l") && !k.equals("o")).toList()));
        return Rows.pageOf(rows.stream().map(r -> { var m = Rows.api(r); m.remove("tenantId"); return m; }).toList(), page, size, total);
    }

    private static OffsetDateTime ts(String s, boolean end) {
        if (s == null || s.isBlank()) return null;
        try {
            if (s.length() == 10) return LocalDate.parse(s).plusDays(end ? 1 : 0).atStartOfDay().atOffset(ZoneOffset.UTC);
            return OffsetDateTime.parse(s);
        } catch (java.time.format.DateTimeParseException e) { throw ApiException.bad("Invalid date: " + s); }
    }
}
