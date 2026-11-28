package com.crmji.shared;

import com.crmji.audit.AuditService;
import com.crmji.integration.OutboxService;
import com.crmji.security.CrmPrincipal;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Generic, secure CRUD over an {@link EntityDef}: whitelisted fields (no mass assignment), typed validation,
 * RBAC + owner scoping (ABAC), optimistic locking, audit trail and outbox events in the same transaction.
 * The tenant comes only from TenantContext; a client-supplied tenant id is rejected as an unknown field.
 */
@Service
public class CrudService {
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private final JdbcClient jdbc;
    private final AuditService audit;
    private final OutboxService outbox;

    public CrudService(JdbcClient jdbc, AuditService audit, OutboxService outbox) { this.jdbc = jdbc; this.audit = audit; this.outbox = outbox; }
    private CustomFieldValidator customFields;
    @org.springframework.beans.factory.annotation.Autowired(required = false) void setCustomFields(CustomFieldValidator v) { this.customFields = v; }

    // ------------------------------------------------------------------ read
    @Transactional(readOnly = true)
    public Map<String, Object> list(EntityDef d, Map<String, String> q) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need(d.perm("read"));
        Map<String, Object> prm = new HashMap<>();
        StringBuilder where = new StringBuilder("1=1");
        scope(d, p, where, prm);
        for (Field f : d.fields) {
            if (!f.filter) continue;
            String raw = q.get(f.api);
            if (raw == null || raw.isBlank()) continue;
            List<Object> vals = new ArrayList<>();
            for (String part : raw.split(",")) vals.add(coerce(f, part.trim()));
            String name = "f_" + f.col;
            if (vals.size() == 1) { where.append(" AND t.").append(f.col).append(" = :").append(name); prm.put(name, vals.get(0)); }
            else { where.append(" AND t.").append(f.col).append(" IN (:").append(name).append(")"); prm.put(name, vals); }
        }
        d.customFilters.forEach((param, sql) -> { if ("true".equalsIgnoreCase(q.get(param))) where.append(" AND (").append(sql).append(")"); });
        if (q.get("createdFrom") != null) { where.append(" AND t.created_at >= :cf"); prm.put("cf", instant(q.get("createdFrom"), false)); }
        if (q.get("createdTo") != null) { where.append(" AND t.created_at < :ct"); prm.put("ct", instant(q.get("createdTo"), true)); }
        String text = q.get("q");
        if (text != null && !text.isBlank()) {
            List<String> ors = new ArrayList<>();
            for (Field f : d.fields) if (f.search) ors.add("lower(CAST(t." + f.col + " AS text)) LIKE :q ESCAPE '\\'");
            if (!ors.isEmpty()) {
                where.append(" AND (").append(String.join(" OR ", ors)).append(")");
                prm.put("q", "%" + text.trim().toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
            }
        }
        int page = Math.max(0, intParam(q.get("page"), 0));
        int size = Math.min(200, Math.max(1, intParam(q.get("size"), 25)));
        prm.put("limit", size); prm.put("offset", (long) page * size);
        String from = " FROM " + d.table + " t WHERE " + where + (d.fixedWhere != null ? " AND (" + d.fixedWhere + ")" : "");
        long total = jdbc.sql("SELECT count(*)" + from).params(prm).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql("SELECT " + select(d) + from + " ORDER BY " + order(d, q.get("sort")) + " LIMIT :limit OFFSET :offset")
            .params(prm).query().listOfRows();
        return Rows.pageOf(rows.stream().map(CrudService::clean).toList(), page, size, total);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(EntityDef d, UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need(d.perm("read"));
        return clean(fetch(d, id, false, true));
    }

    /** Raw (snake_case) row visible to the caller, optionally locked. Throws 404 when missing or out of scope. */
    @Transactional
    public Map<String, Object> load(EntityDef d, UUID id, boolean forUpdate) { return fetch(d, id, forUpdate, false); }

    private Map<String, Object> fetch(EntityDef d, UUID id, boolean forUpdate, boolean withExtra) {
        CrmPrincipal p = CrmPrincipal.require();
        Map<String, Object> prm = new HashMap<>();
        prm.put("id", id);
        StringBuilder where = new StringBuilder("t.id = :id");
        scope(d, p, where, prm);
        if (d.fixedWhere != null) where.append(" AND (").append(d.fixedWhere).append(")");
        List<Map<String, Object>> r = jdbc.sql("SELECT " + (withExtra ? select(d) : "t.*") + " FROM " + d.table + " t WHERE " + where + (forUpdate ? " FOR UPDATE OF t" : ""))
            .params(prm).query().listOfRows();
        if (r.isEmpty()) throw ApiException.notFound(d.aggregate == null ? d.resource : d.aggregate);
        return r.get(0);
    }

    // ------------------------------------------------------------------ write
    @Transactional
    public Map<String, Object> create(EntityDef d, Map<String, Object> body) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need(d.perm("write"));
        List<Map<String, String>> errs = new ArrayList<>();
        Map<String, Object> v = bind(d, body, false, errs);
        if (d.ownerCol != null) {
            UUID owner = (UUID) v.get(d.ownerCol);
            if (owner == null) { if (!(d.ownerOptional && p.has(d.perm("all")))) v.put(d.ownerCol, p.userId()); }
            else if (!owner.equals(p.userId()) && !p.has(d.perm("all"))) throw ApiException.forbidden("You may only assign records to yourself");
        }
        v.putAll(d.fixedValues);
        if (customFields != null) customFields.validate(d, v, false);
        d.hook.beforeCreate(v);
        for (Field f : d.fields) if (f.required && v.get(f.col) == null) errs.add(Map.of("field", f.api, "message", "is required"));
        if (!errs.isEmpty()) throw new ApiException(422, "VALIDATION_FAILED", "Validation failed", errs);

        UUID id = UUID.randomUUID();
        List<String> cols = new ArrayList<>(List.of("id", "tenant_id", "created_by", "updated_by"));
        List<String> vals = new ArrayList<>(List.of(":id", ":tenant", ":me", ":me"));
        Map<String, Object> prm = new HashMap<>();
        prm.put("id", id); prm.put("tenant", TenantContext.require()); prm.put("me", p.userId());
        for (Field f : d.fields) {
            if (!v.containsKey(f.col)) continue;
            cols.add(f.col); vals.add(f.type == Field.Type.JSON ? "CAST(:p_" + f.col + " AS jsonb)" : ":p_" + f.col);
            prm.put("p_" + f.col, bindValue(f, v.get(f.col)));
        }
        Map<String, Object> row = jdbc.sql("INSERT INTO " + d.table + " (" + String.join(",", cols) + ") VALUES (" + String.join(",", vals) + ") RETURNING *")
            .params(prm).query().singleRow();
        if (d.audited) audit.record(d.resource + ".created", d.aggregate == null ? d.resource : d.aggregate, id, null, clean(row));
        if (d.eventPrefix != null) outbox.publish(d.eventPrefix + ".created", d.aggregate, id, Map.of("id", id));
        d.hook.afterCreate(row);
        return clean(fetch(d, id, false, true));
    }

    @Transactional
    public Map<String, Object> update(EntityDef d, UUID id, Map<String, Object> body) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need(d.perm("write"));
        if (body.get("version") == null) throw ApiException.invalid("version", "is required for updates (optimistic locking)");
        int version;
        try { version = ((Number) body.get("version")).intValue(); } catch (ClassCastException e) { throw ApiException.invalid("version", "must be a number"); }
        Map<String, Object> existing = fetch(d, id, true, false);
        if (((Number) existing.get("version")).intValue() != version)
            throw ApiException.conflict("VERSION_CONFLICT", "The record was changed by someone else. Reload it and apply your change again.");
        Map<String, Object> rest = new LinkedHashMap<>(body);
        rest.remove("version");
        List<Map<String, String>> errs = new ArrayList<>();
        Map<String, Object> ch = bind(d, rest, true, errs);
        if (!errs.isEmpty()) throw new ApiException(422, "VALIDATION_FAILED", "Validation failed", errs);
        if (ch.isEmpty()) throw ApiException.bad("Nothing to update");
        if (d.ownerCol != null && ch.containsKey(d.ownerCol)) {
            UUID owner = (UUID) ch.get(d.ownerCol);
            if (!Objects.equals(owner, p.userId()) && !p.has(d.perm("all"))) throw ApiException.forbidden("You may only assign records to yourself");
            if (owner == null) throw ApiException.invalid(Rows.camel(d.ownerCol), "cannot be empty");
        }
        if (customFields != null) customFields.validate(d, ch, true);
        d.hook.beforeUpdate(existing, ch);
        ch.entrySet().removeIf(e -> Objects.equals(norm(existing.get(e.getKey())), norm(e.getValue())));
        if (ch.isEmpty()) return clean(fetch(d, id, false, true));
        for (Field f : d.fields) if (f.required && ch.containsKey(f.col) && ch.get(f.col) == null)
            throw ApiException.invalid(f.api, "is required");

        List<String> sets = new ArrayList<>(List.of("updated_at = now()", "updated_by = :me", "version = version + 1"));
        Map<String, Object> prm = new HashMap<>();
        prm.put("id", id); prm.put("me", p.userId());
        for (Field f : d.fields) {
            if (!ch.containsKey(f.col)) continue;
            sets.add(f.col + " = " + (f.type == Field.Type.JSON ? "CAST(:p_" + f.col + " AS jsonb)" : ":p_" + f.col));
            prm.put("p_" + f.col, bindValue(f, ch.get(f.col)));
        }
        Map<String, Object> row = jdbc.sql("UPDATE " + d.table + " SET " + String.join(", ", sets) + " WHERE id = :id RETURNING *").params(prm).query().singleRow();
        Map<String, Object> before = new LinkedHashMap<>(), after = new LinkedHashMap<>();
        for (String c : ch.keySet()) { before.put(Rows.camel(c), existing.get(c)); after.put(Rows.camel(c), row.get(c)); }
        if (d.audited) audit.record(d.resource + ".updated", d.aggregate == null ? d.resource : d.aggregate, id, Rows.api(before), Rows.api(after));
        if (d.eventPrefix != null) outbox.publish(d.eventPrefix + ".updated", d.aggregate, id, Map.of("id", id, "changed", ch.keySet().stream().map(Rows::camel).toList()));
        d.hook.afterUpdate(existing, row);
        return clean(fetch(d, id, false, true));
    }

    @Transactional
    public void delete(EntityDef d, UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need(d.perm("delete"));
        Map<String, Object> existing = fetch(d, id, true, false);
        try { jdbc.sql("DELETE FROM " + d.table + " WHERE id = :id").param("id", id).update(); }
        catch (DataIntegrityViolationException e) { throw ApiException.conflict("IN_USE", "The record is referenced by other records and cannot be deleted"); }
        audit.record(d.resource + ".deleted", d.aggregate == null ? d.resource : d.aggregate, id, clean(existing), null);
        if (d.eventPrefix != null) outbox.publish(d.eventPrefix + ".deleted", d.aggregate, id, Map.of("id", id));
    }

    // ------------------------------------------------------------------ binding and validation
    private Map<String, Object> bind(EntityDef d, Map<String, Object> body, boolean update, List<Map<String, String>> errs) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Field> byApi = new HashMap<>();
        for (Field f : d.fields) byApi.put(f.api, f);
        for (Map.Entry<String, Object> e : body.entrySet()) {
            Field f = byApi.get(e.getKey());
            if (f == null || f.system) { errs.add(Map.of("field", e.getKey(), "message", "is not a writable field")); continue; }
            if (update && f.immutable) { errs.add(Map.of("field", f.api, "message", "cannot be changed")); continue; }
            try { out.put(f.col, coerce(f, e.getValue())); }
            catch (ApiException ex) { errs.add(ex.details.get(0)); }
        }
        return out;
    }

    private Object coerce(Field f, Object v) {
        if (v == null || (v instanceof String s && s.isBlank())) {
            if (f.required) throw ApiException.invalid(f.api, "is required");
            return null;
        }
        try {
            switch (f.type) {
                case TEXT -> {
                    if (!(v instanceof String || v instanceof Number || v instanceof Boolean)) throw ApiException.invalid(f.api, "must be text");
                    String s = v.toString().trim();
                    if (f.max > 0 && s.length() > f.max) throw ApiException.invalid(f.api, "must be at most " + f.max + " characters");
                    if (f.allowed != null && !f.allowed.contains(s)) throw ApiException.invalid(f.api, "must be one of " + f.allowed);
                    if (f.email && !EMAIL.matcher(s).matches()) throw ApiException.invalid(f.api, "must be a valid e-mail address");
                    return s;
                }
                case INT -> { return v instanceof Number n ? n.intValue() : Integer.parseInt(v.toString().trim()); }
                case DECIMAL -> {
                    BigDecimal b = v instanceof Number ? new BigDecimal(v.toString()) : new BigDecimal(v.toString().trim());
                    if (b.abs().compareTo(new BigDecimal("9999999999999999.99")) > 0) throw ApiException.invalid(f.api, "is out of range");
                    return b;
                }
                case BOOL -> {
                    if (v instanceof Boolean b) return b;
                    String s = v.toString().trim().toLowerCase();
                    if (s.equals("true") || s.equals("false")) return Boolean.parseBoolean(s);
                    throw ApiException.invalid(f.api, "must be true or false");
                }
                case DATE -> { return LocalDate.parse(v.toString().trim()); }
                case TIMESTAMP -> { return OffsetDateTime.parse(v.toString().trim()); }
                case UUID -> { return UUID.fromString(v.toString().trim()); }
                case TEXT_ARRAY -> {
                    if (!(v instanceof Collection<?> c)) throw ApiException.invalid(f.api, "must be a list of text values");
                    List<String> l = new ArrayList<>();
                    for (Object o : c) l.add(String.valueOf(o).trim());
                    if (l.size() > 50) throw ApiException.invalid(f.api, "has too many values");
                    return l;
                }
                case JSON -> {
                    if (!(v instanceof Map<?, ?> || v instanceof Collection<?>)) throw ApiException.invalid(f.api, "must be an object or a list");
                    return v;
                }
            }
        } catch (java.time.format.DateTimeParseException | IllegalArgumentException e) {
            if (e instanceof ApiException) throw e;
            throw ApiException.invalid(f.api, "has an invalid format");
        }
        return v;
    }

    private static Object bindValue(Field f, Object v) {
        if (v == null) return null;
        return switch (f.type) {
            case JSON -> Rows.json(v);
            case TEXT_ARRAY -> ((List<?>) v).toArray(new String[0]);
            default -> v;
        };
    }

    /** Normalise for change detection between DB values and coerced input. */
    private static Object norm(Object v) {
        if (v instanceof BigDecimal b) return b.stripTrailingZeros();
        if (v instanceof Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime o) return o.toInstant();
        if (v instanceof java.sql.Date sd) return sd.toLocalDate();
        if (v instanceof java.sql.Array a) { try { return List.of((Object[]) a.getArray()); } catch (Exception e) { return v; } }
        if (v instanceof List<?> l) return List.copyOf(l);
        if (v instanceof Map<?, ?> m) return Rows.json(m);
        if (v instanceof org.postgresql.util.PGobject g) return Rows.tree(g.getValue()).toString();
        return v;
    }

    // ------------------------------------------------------------------ helpers
    private void scope(EntityDef d, CrmPrincipal p, StringBuilder where, Map<String, Object> prm) {
        if (d.ownerCol != null && !p.has(d.perm("all"))) { where.append(" AND t.").append(d.ownerCol).append(" = :me"); prm.put("me", p.userId()); }
    }
    private static String select(EntityDef d) {
        return "t.*" + d.extraSelect.stream().map(s -> ", " + s).reduce("", String::concat);
    }
    private static String order(EntityDef d, String sort) {
        if (sort != null && !sort.isBlank()) {
            boolean desc = sort.startsWith("-");
            String api = desc ? sort.substring(1) : sort;
            String col = null;
            for (Field f : d.fields) if (f.sort && f.api.equals(api)) col = f.col;
            if (api.equals("createdAt")) col = "created_at";
            if (api.equals("updatedAt")) col = "updated_at";
            if (col != null) return "t." + col + (desc ? " DESC" : " ASC") + ", t.id";
        }
        return d.defaultSort.replaceAll("(^|, *)([a-z_]+)", "$1t.$2") + ", t.id";
    }
    private static int intParam(String s, int def) { try { return s == null ? def : Integer.parseInt(s); } catch (NumberFormatException e) { return def; } }
    private static OffsetDateTime instant(String s, boolean endExclusive) {
        try {
            if (s.length() == 10) { LocalDate d = LocalDate.parse(s); return d.plusDays(endExclusive ? 1 : 0).atStartOfDay().atOffset(ZoneOffset.UTC); }
            return OffsetDateTime.parse(s);
        } catch (java.time.format.DateTimeParseException e) { throw ApiException.bad("Invalid date filter: " + s); }
    }
    public static Map<String, Object> clean(Map<String, Object> row) {
        Map<String, Object> m = Rows.api(row);
        m.remove("tenantId");
        return m;
    }
}
