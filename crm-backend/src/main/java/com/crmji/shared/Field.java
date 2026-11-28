package com.crmji.shared;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/** Declarative description of one API field / column. Drives validation, binding, filtering and sorting. */
public final class Field {
    public enum Type { TEXT, INT, DECIMAL, BOOL, DATE, TIMESTAMP, UUID, TEXT_ARRAY, JSON }

    public final String col, api;
    public final Type type;
    public boolean required, immutable, system, filter, sort, search, email;
    public int max;
    public Set<String> allowed;

    private Field(String col, Type type) { this.col = col; this.api = Rows.camel(col); this.type = type; }

    public static Field text(String c) { return new Field(c, Type.TEXT); }
    public static Field integer(String c) { return new Field(c, Type.INT); }
    public static Field decimal(String c) { return new Field(c, Type.DECIMAL); }
    public static Field bool(String c) { return new Field(c, Type.BOOL); }
    public static Field date(String c) { return new Field(c, Type.DATE); }
    public static Field ts(String c) { return new Field(c, Type.TIMESTAMP); }
    public static Field uuid(String c) { return new Field(c, Type.UUID); }
    public static Field tags(String c) { return new Field(c, Type.TEXT_ARRAY); }
    public static Field json(String c) { return new Field(c, Type.JSON); }

    public Field req() { required = true; return this; }
    public Field imm() { immutable = true; return this; }
    /** Set only by server-side workflows, never accepted from the API body. */
    public Field sys() { system = true; return this; }
    public Field filter() { filter = true; return this; }
    public Field sort() { sort = true; return this; }
    public Field search() { search = true; return this; }
    public Field email() { email = true; return this; }
    public Field max(int n) { max = n; return this; }
    public Field in(String... v) { allowed = new LinkedHashSet<>(Arrays.asList(v)); return this; }
}
