package com.crmji.sync;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.CrudService;
import com.crmji.shared.EntityRegistry;
import com.crmji.shared.Rows;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.postgresql.util.PGobject;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Offline synchronisation for the mobile app (SRS 5.18). Deliberately small scope: the caller's own tasks can be created, edited and
 * completed offline; leads are cached read-only. Rules:
 * <ul>
 * <li>every change has a client operation id; a retried upload gets the stored answer and is never applied twice;</li>
 * <li>a change made against an old version is NOT applied: the server answers CONFLICT with its current record, and the user decides
 *     (nothing is silently overwritten); "keep mine" is a new operation against the new version;</li>
 * <li>a rejected change (validation, permission, record gone) is final and reported, never retried;</li>
 * <li>each change goes through the same service as the online API, so permissions, validation, audit and events are identical.</li>
 * </ul>
 */
@Service
public class SyncService {
    public static final int MAX_OPS = 100, RETENTION_DAYS = 7;
    public record Op(UUID opId, String type, UUID id, Integer baseVersion, Map<String, Object> fields) {}
    public record PushIn(List<Op> operations) {}

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final CrudService crud;
    private final EntityRegistry registry;
    private final com.fasterxml.jackson.databind.ObjectMapper mapper;     // the application's mapper, so a stored answer reads exactly like a live one (ISO dates)

    public SyncService(JdbcClient jdbc, PlatformTransactionManager tm, CrudService crud, EntityRegistry registry, com.fasterxml.jackson.databind.ObjectMapper mapper) {
        this.mapper = mapper;
        this.jdbc = jdbc; this.tx = new TransactionTemplate(tm); this.crud = crud; this.registry = registry;
    }

    public Map<String, Object> push(PushIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        if (in == null || in.operations() == null || in.operations().isEmpty()) throw ApiException.bad("operations are required");
        if (in.operations().size() > MAX_OPS) throw ApiException.bad("At most " + MAX_OPS + " operations per upload");
        List<Map<String, Object>> results = new ArrayList<>();
        for (Op op : in.operations()) results.add(one(p, op));
        return Map.of("results", results, "serverTime", OffsetDateTime.now().toString());
    }

    private Map<String, Object> one(CrmPrincipal p, Op op) {
        if (op == null || op.opId() == null) return fail(null, "REJECTED", "BAD_OPERATION", "opId is required");
        Map<String, Object> stored = tx.execute(s -> jdbc.sql("SELECT result FROM sync.applied_ops WHERE user_id = :u AND op_id = :o")
            .param("u", p.userId()).param("o", op.opId()).query().listOfRows().stream().findFirst().map(r -> Rows.tree(((PGobject) r.get("result")).getValue())).map(n -> {
                @SuppressWarnings("unchecked") Map<String, Object> m = mapper.convertValue(n, LinkedHashMap.class);
                return m;
            }).orElse(null));
        if (stored != null) { stored.put("replayed", true); return stored; }

        Map<String, Object> res;
        try {
            res = tx.execute(s -> apply(op));
        } catch (ApiException e) {
            res = classify(op, e);
        } catch (RuntimeException e) {
            throw e;                                       // unexpected: not stored, so the client's retry is processed again
        }
        Map<String, Object> out = res;
        tx.executeWithoutResult(s -> jdbc.sql("INSERT INTO sync.applied_ops (tenant_id, user_id, op_id, status, result) VALUES (platform.current_tenant(), :u, :o, :st, CAST(:r AS jsonb)) ON CONFLICT DO NOTHING")
            .param("u", p.userId()).param("o", op.opId()).param("st", out.get("status")).param("r", json(out)).update());
        return out;
    }

    private String json(Object o) {
        try { return mapper.writeValueAsString(o); } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private Map<String, Object> apply(Op op) {
        var tasks = registry.require("tasks");
        Map<String, Object> f = op.fields() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(op.fields());
        String type = op.type() == null ? "" : op.type();
        switch (type) {
            case "TASK_CREATE" -> {
                return ok(op, crud.create(tasks, f));
            }
            case "TASK_UPDATE", "TASK_COMPLETE" -> {
                if (op.id() == null) throw ApiException.invalid("id", "is required");
                if (op.baseVersion() == null) throw ApiException.invalid("baseVersion", "is required");
                if (type.equals("TASK_COMPLETE")) { f.put("status", "COMPLETED"); }
                f.put("version", op.baseVersion());
                if (type.equals("TASK_COMPLETE")) {
                    Map<String, Object> cur = crud.get(tasks, op.id());
                    if ("COMPLETED".equals(cur.get("status"))) { Map<String, Object> r = ok(op, cur); r.put("note", "The task was already completed"); return r; }
                }
                return ok(op, crud.update(tasks, op.id(), f));
            }
            default -> throw ApiException.invalid("type", "must be TASK_CREATE, TASK_UPDATE or TASK_COMPLETE");
        }
    }

    private Map<String, Object> classify(Op op, ApiException e) {
        if ("VERSION_CONFLICT".equals(e.code)) {
            Map<String, Object> r = fail(op.opId(), "CONFLICT", e.code, "The task was changed on the server after you last synced");
            try { r.put("server", tx.execute(s -> crud.get(registry.require("tasks"), op.id()))); } catch (ApiException gone) { /* handled below */ }
            return r;
        }
        return fail(op.opId(), "REJECTED", e.code, e.getMessage());
    }

    private static Map<String, Object> ok(Op op, Map<String, Object> record) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("opId", op.opId()); r.put("status", "APPLIED"); r.put("record", record);
        return r;
    }
    private static Map<String, Object> fail(UUID opId, String status, String code, String message) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("opId", opId); r.put("status", status); r.put("code", code); r.put("message", message);
        return r;
    }

    /** Snapshot of what the device may cache. Everything is read through the caller's own permissions. */
    public Map<String, Object> pull() {
        CrmPrincipal p = CrmPrincipal.require();
        return tx.execute(s -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("serverTime", OffsetDateTime.now().toString());
            out.put("retentionDays", RETENTION_DAYS);      // the app erases cached data that has not been refreshed within this time
            out.put("user", Map.of("id", p.userId(), "name", p.name() == null ? "" : p.name(), "email", p.email()));
            if (p.has("activity.read")) {
                out.put("tasks", Rows.api(jdbc.sql("""
                    SELECT a.*, (SELECT l.name FROM sales.leads l WHERE l.id = a.lead_id) AS lead_name,
                           (SELECT ac.name FROM sales.accounts ac WHERE ac.id = a.account_id) AS account_name
                    FROM sales.activities a
                    WHERE a.type = 'TASK' AND a.owner_id = :me AND (a.status = 'OPEN' OR a.completed_at > now() - interval '30 days')
                    ORDER BY a.due_at NULLS LAST, a.created_at DESC LIMIT 500""").param("me", p.userId()).query().listOfRows()));
            }
            if (p.has("lead.read")) {
                @SuppressWarnings("unchecked") List<Map<String, Object>> items = (List<Map<String, Object>>) crud.list(registry.require("leads"), Map.of("size", "200", "status", "NEW,CONTACTED,QUALIFIED")).get("items");
                out.put("leads", items);
            }
            return out;
        });
    }
}
