package com.crmji.enterprise;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.CrudService;
import com.crmji.shared.EntityDef;
import com.crmji.shared.EntityRegistry;
import com.crmji.shared.Field;
import com.crmji.shared.Rows;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Custom report builder (SRS 13.8) and the controlled reporting interface the AI assistant is meant to use (SRS 14.1): a report is a small validated
 * definition (module, group-by, one aggregate, filters). Table and column names are never taken from the request: they come from the module's EntityDef
 * field list, values are bound parameters, and record-level security is the same owner scoping as the module's own API.
 */
@Service
public class ReportService {
    /** report module -> EntityDef resource */
    static final Map<String, String> MODULES = Map.of("leads", "leads", "accounts", "accounts", "contacts", "contacts", "opportunities", "opportunities", "tasks", "tasks",
        "contracts", "contracts", "orders", "sales-orders", "subscriptions", "subscriptions", "visits", "visits");
    private static final Set<String> OPS = Set.of("EQ", "NE", "GT", "GTE", "LT", "LTE", "CONTAINS", "EMPTY", "NOT_EMPTY", "OLDER_THAN_DAYS", "NEWER_THAN_DAYS");
    private static final Set<String> BUCKETS = Set.of("day", "week", "month", "quarter", "year");

    public record Filter(String field, String op, Object value) {}
    public record Definition(String module, String groupBy, String bucket, String metric, String field, List<Filter> filters, Integer limit) {}

    private final JdbcClient jdbc;
    private final EntityRegistry reg;
    private final CrudService crud;
    private final AuditService audit;
    public ReportService(JdbcClient jdbc, EntityRegistry reg, CrudService crud, AuditService audit) { this.jdbc = jdbc; this.reg = reg; this.crud = crud; this.audit = audit; }

    @Transactional(readOnly = true)
    public Map<String, Object> run(Definition d) { return execute(d, false); }

    @Transactional(readOnly = true)
    public Map<String, Object> runSaved(UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("report.read");
        Map<String, Object> r = crud.get(reg.require("saved-reports"), id);       // the definition is shared; the DATA is always scoped to the caller by execute()
        com.fasterxml.jackson.databind.JsonNode def = AutomationService.tree(r.get("definition"));
        Definition d = new Definition((String) r.get("module"), text(def, "groupBy"), text(def, "bucket"), text(def, "metric"), text(def, "field"), filters(def.path("filters")), def.path("limit").isInt() ? def.path("limit").asInt() : null);
        return execute(d, false);
    }

    @Transactional
    public String csv(Definition d) {
        Map<String, Object> res = execute(d, true);
        StringBuilder sb = new StringBuilder("group,value\n");
        for (Object o : (List<?>) res.get("rows")) { @SuppressWarnings("unchecked") Map<String, Object> r = (Map<String, Object>) o; sb.append(cell(r.get("key"))).append(',').append(cell(r.get("value"))).append('\n'); }
        audit.record("report.exported", "report", null, Map.of("module", d.module(), "rows", ((List<?>) res.get("rows")).size()));
        return sb.toString();
    }
    /** CSV cell with formula-injection protection (a cell starting with = + - @ is prefixed with an apostrophe). */
    private static String cell(Object v) {
        String s = v == null ? "" : v.toString();
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 && !s.matches("^-?\\d+(\\.\\d+)?$")) s = "'" + s;
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private Map<String, Object> execute(Definition d, boolean forExport) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("report.read");
        String resource = MODULES.get(d.module());
        if (resource == null) throw ApiException.invalid("module", "must be one of " + MODULES.keySet());
        EntityDef def = reg.require(resource);
        p.need(def.perm("read"));                                                                   // a report never shows a module the user cannot open
        String metric = d.metric() == null ? "COUNT" : d.metric().toUpperCase();
        if (!Set.of("COUNT", "SUM", "AVG", "MIN", "MAX").contains(metric)) throw ApiException.invalid("metric", "must be COUNT, SUM, AVG, MIN or MAX");
        String agg;
        if (metric.equals("COUNT")) agg = "count(*)";
        else {
            Field f = column(def, d.field(), "field");
            if (f.type != Field.Type.DECIMAL && f.type != Field.Type.INT) throw ApiException.invalid("field", "must be a number to " + metric);
            agg = metric.toLowerCase() + "(t." + f.col + ")";
        }
        Map<String, Object> prm = new HashMap<>();
        StringBuilder where = new StringBuilder("1=1");
        if (def.ownerCol != null && !p.has(def.perm("all"))) { where.append(" AND t.").append(def.ownerCol).append(" = :me"); prm.put("me", p.userId()); }
        if (def.fixedWhere != null) where.append(" AND (").append(def.fixedWhere).append(")");
        int i = 0;
        for (Filter f : d.filters() == null ? List.<Filter>of() : d.filters()) {
            if (f.op() == null || !OPS.contains(f.op())) throw ApiException.invalid("filters", "operator must be one of " + OPS);
            Field fld = column(def, f.field(), "filters");
            String p1 = "v" + (i++), c = "t." + fld.col;
            switch (f.op()) {
                case "EMPTY" -> where.append(" AND ").append(c).append(" IS NULL");
                case "NOT_EMPTY" -> where.append(" AND ").append(c).append(" IS NOT NULL");
                case "CONTAINS" -> { where.append(" AND lower(CAST(").append(c).append(" AS text)) LIKE :").append(p1).append(" ESCAPE '\\'");
                    prm.put(p1, "%" + String.valueOf(f.value()).toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"); }
                case "OLDER_THAN_DAYS" -> { where.append(" AND ").append(c).append(" < now() - make_interval(days => :").append(p1).append(")"); prm.put(p1, days(f.value())); }
                case "NEWER_THAN_DAYS" -> { where.append(" AND ").append(c).append(" >= now() - make_interval(days => :").append(p1).append(")"); prm.put(p1, days(f.value())); }
                default -> { where.append(" AND ").append(c).append(switch (f.op()) { case "EQ" -> " = "; case "NE" -> " <> "; case "GT" -> " > "; case "GTE" -> " >= "; case "LT" -> " < "; default -> " <= "; })
                    .append(":").append(p1); prm.put(p1, typed(fld, f.value())); }
            }
        }
        String key = "NULL", groupSql = "";
        if (d.groupBy() != null && !d.groupBy().isBlank()) {
            Field g = column(def, d.groupBy(), "groupBy");
            if (g.type == Field.Type.JSON || g.type == Field.Type.TEXT_ARRAY) throw ApiException.invalid("groupBy", "cannot group by " + d.groupBy());
            if (d.bucket() != null && !d.bucket().isBlank()) {
                if (!BUCKETS.contains(d.bucket())) throw ApiException.invalid("bucket", "must be one of " + BUCKETS);
                if (g.type != Field.Type.DATE && g.type != Field.Type.TIMESTAMP) throw ApiException.invalid("bucket", "only applies to date fields");
                key = "to_char(date_trunc('" + d.bucket() + "', t." + g.col + "), 'YYYY-MM-DD')";       // bucket validated against BUCKETS above
            } else key = "CAST(t." + g.col + " AS text)";
            groupSql = " GROUP BY 1 ORDER BY " + (g.type == Field.Type.DATE || g.type == Field.Type.TIMESTAMP ? "1 ASC" : "2 DESC NULLS LAST");
        }
        int limit = Math.min(forExport ? 5000 : 500, Math.max(1, d.limit() == null ? 100 : d.limit()));
        prm.put("limit", limit);
        List<Map<String, Object>> rows = jdbc.sql("SELECT " + key + " AS key, " + agg + " AS value FROM " + def.table + " t WHERE " + where + groupSql + " LIMIT :limit").params(prm).query().listOfRows();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) { Map<String, Object> x = new LinkedHashMap<>(); x.put("key", r.get("key")); x.put("value", r.get("value")); out.add(x); }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("module", d.module()); res.put("metric", metric); res.put("rows", out);
        res.put("scope", def.ownerCol != null && !p.has(def.perm("all")) ? "OWN" : "ALL");
        return res;
    }

    private Field column(EntityDef def, String name, String param) {
        if (name == null || name.isBlank()) throw ApiException.invalid(param, "is required");
        String col = Rows.snake(name);
        Field f = def.field(col);
        if (f == null) throw ApiException.invalid(param, name + " is not a field of this module");
        return f;
    }
    private static int days(Object v) {
        try { int n = Integer.parseInt(String.valueOf(v)); if (n < 0 || n > 36500) throw new NumberFormatException(); return n; }
        catch (NumberFormatException e) { throw ApiException.invalid("filters", "day counts must be whole numbers from 0 to 36500"); }
    }
    private static Object typed(Field f, Object v) {
        if (v == null) throw ApiException.invalid("filters", "needs a value");
        String s = v.toString();
        try {
            return switch (f.type) {
                case INT -> Integer.parseInt(s);
                case DECIMAL -> new java.math.BigDecimal(s);
                case BOOL -> Boolean.parseBoolean(s);
                case DATE -> java.time.LocalDate.parse(s);
                case TIMESTAMP -> java.sql.Timestamp.from(java.time.Instant.parse(s));
                case UUID -> UUID.fromString(s);
                default -> s;
            };
        } catch (RuntimeException e) { throw ApiException.invalid("filters", "value for " + f.api + " is not a valid " + f.type.name().toLowerCase()); }
    }
    private static String text(com.fasterxml.jackson.databind.JsonNode n, String k) { return n.hasNonNull(k) ? n.get(k).asText() : null; }
    private static List<Filter> filters(com.fasterxml.jackson.databind.JsonNode n) {
        List<Filter> l = new ArrayList<>();
        if (n != null && n.isArray()) for (com.fasterxml.jackson.databind.JsonNode f : n) l.add(new Filter(text(f, "field"), text(f, "op"), f.has("value") && !f.get("value").isNull() ? f.get("value").asText() : null));
        return l;
    }
}
