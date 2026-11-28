package com.crmji.shared;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Describes a tenant-owned resource served by the generic CRUD framework. */
public final class EntityDef {
    public interface Hook {
        default void beforeCreate(Map<String, Object> values) {}
        default void afterCreate(Map<String, Object> row) {}
        default void beforeUpdate(Map<String, Object> existing, Map<String, Object> changes) {}
        default void afterUpdate(Map<String, Object> before, Map<String, Object> after) {}
    }

    public final String resource, table, perm;
    public String eventPrefix, aggregate, ownerCol, defaultSort = "created_at DESC";
    public String fixedWhere;                          // static SQL, never built from user input
    public final Map<String, Object> fixedValues = new LinkedHashMap<>();
    public final Map<String, String> customFilters = new LinkedHashMap<>();   // query-param -> static SQL fragment
    public final List<String> extraSelect = new ArrayList<>();                // static SQL, alias "t" is the entity table
    public final List<Field> fields = new ArrayList<>();
    public boolean versioned = true, audited = true, ownerOptional;
    public Hook hook = new Hook() {};

    public EntityDef(String resource, String table, String perm) { this.resource = resource; this.table = table; this.perm = perm; }

    public EntityDef fields(Field... f) { fields.addAll(List.of(f)); return this; }
    public EntityDef owner(String col) { ownerCol = col; return this; }
    /** Users with the "all" permission may leave the owner empty (the assignment workflow fills it). */
    public EntityDef ownerOptional() { ownerOptional = true; return this; }
    public EntityDef events(String prefix) { eventPrefix = prefix; aggregate = prefix; return this; }
    public EntityDef sort(String s) { defaultSort = s; return this; }
    public EntityDef where(String w) { fixedWhere = w; return this; }
    public EntityDef fixed(String col, Object v) { fixedValues.put(col, v); return this; }
    public EntityDef filter(String param, String sql) { customFilters.put(param, sql); return this; }
    public EntityDef extra(String sql) { extraSelect.add(sql); return this; }
    public EntityDef hook(Hook h) { hook = h; return this; }
    public EntityDef plain() { versioned = false; return this; }

    /** Override the permission for read/write/delete; null means "any authenticated user". */
    public EntityDef perms(String read, String write, String delete) {
        override.put("read", read); override.put("write", write); override.put("delete", delete); return this;
    }
    private final Map<String, String> override = new LinkedHashMap<>();

    public Field field(String col) { return fields.stream().filter(f -> f.col.equals(col)).findFirst().orElse(null); }
    public String perm(String action) { return override.containsKey(action) ? override.get(action) : perm + "." + action; }
}
