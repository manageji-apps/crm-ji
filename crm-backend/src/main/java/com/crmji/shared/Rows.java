package com.crmji.shared;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Array;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.postgresql.util.PGobject;

/** Turns JDBC rows into API maps: camelCase keys, arrays as lists, jsonb as JSON. */
public final class Rows {
    private static final ObjectMapper OM = new ObjectMapper();
    private Rows() {}

    public static String camel(String snake) {
        StringBuilder b = new StringBuilder();
        boolean up = false;
        for (char c : snake.toCharArray()) {
            if (c == '_') up = true; else { b.append(up ? Character.toUpperCase(c) : c); up = false; }
        }
        return b.toString();
    }
    public static String snake(String camel) { return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(); }

    public static Map<String, Object> api(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> out.put(camel(k), value(v)));
        return out;
    }
    public static List<Map<String, Object>> api(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) out.add(api(r));
        return out;
    }
    private static Object value(Object v) {
        try {
            if (v instanceof Array a) { Object arr = a.getArray(); return arr instanceof Object[] o ? Arrays.asList(o) : arr; }
            if (v instanceof PGobject g && ("jsonb".equals(g.getType()) || "json".equals(g.getType()))) return OM.readTree(g.getValue());
        } catch (SQLException | java.io.IOException e) { throw new IllegalStateException(e); }
        return v;
    }
    public static String json(Object o) {
        try { return OM.writeValueAsString(o); } catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static JsonNode tree(String s) {
        try { return OM.readTree(s); } catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static Map<String, Object> pageOf(List<Map<String, Object>> items, int page, int size, long total) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items); m.put("page", page); m.put("size", size); m.put("total", total);
        return m;
    }
}
