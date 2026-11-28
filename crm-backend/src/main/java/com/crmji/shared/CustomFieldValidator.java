package com.crmji.shared;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Tenant-defined custom fields (SRS 24.3): values live in the record's `custom` JSON object and are checked against the tenant's active definitions
 * (type, allowed options, required). Unknown keys are rejected, so the object cannot be used to store arbitrary data.
 */
@Component
public class CustomFieldValidator {
    private final JdbcClient jdbc;
    public CustomFieldValidator(JdbcClient jdbc) { this.jdbc = jdbc; }

    public void validate(EntityDef d, Map<String, Object> values, boolean update) {
        if (d.field("custom") == null) return;
        if (update && !values.containsKey("custom")) return;
        Object raw = values.get("custom");
        Map<?, ?> given = raw instanceof Map<?, ?> m ? m : Map.of();
        List<Map<String, Object>> defs = jdbc.sql("SELECT key, label, type, options, required FROM automation.custom_fields WHERE entity = :e AND active")
            .param("e", d.resource).query().listOfRows();
        List<Map<String, String>> errs = new ArrayList<>();
        java.util.Set<String> known = new java.util.HashSet<>();
        for (Map<String, Object> f : defs) {
            String key = (String) f.get("key");
            known.add(key);
            Object v = given.get(key);
            String api = "custom." + key;
            if (v == null || (v instanceof String s && s.isBlank())) {
                if (Boolean.TRUE.equals(f.get("required")) && (!update || values.containsKey("custom"))) errs.add(Map.of("field", api, "message", "is required"));
                continue;
            }
            try {
                switch ((String) f.get("type")) {
                    case "NUMBER" -> new BigDecimal(v.toString());
                    case "DATE" -> LocalDate.parse(v.toString());
                    case "BOOLEAN" -> { if (!(v instanceof Boolean)) throw new IllegalArgumentException(); }
                    case "SELECT" -> {
                        Object o = f.get("options");
                        List<String> opts = o instanceof java.sql.Array a ? java.util.Arrays.stream((Object[]) a.getArray()).map(String::valueOf).toList() : List.of();
                        if (!opts.contains(v.toString())) errs.add(Map.of("field", api, "message", "must be one of " + opts));
                    }
                    default -> { if (v.toString().length() > 2000) errs.add(Map.of("field", api, "message", "is too long")); }
                }
            } catch (IllegalArgumentException | java.time.format.DateTimeParseException | java.sql.SQLException e) {
                errs.add(Map.of("field", api, "message", "has an invalid value for a " + f.get("type") + " field"));
            }
        }
        for (Object k : given.keySet()) if (!known.contains(String.valueOf(k))) errs.add(Map.of("field", "custom." + k, "message", "is not a defined custom field"));
        if (!errs.isEmpty()) throw new ApiException(422, "VALIDATION_FAILED", "Validation failed", errs);
    }
}
