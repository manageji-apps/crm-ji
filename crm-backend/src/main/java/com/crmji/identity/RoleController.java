package com.crmji.identity;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Roles and permissions. Role management needs tenant.admin; the ADMIN role itself is immutable. */
@RestController
@RequestMapping("/api/v1")
public class RoleController {
    public record RoleIn(@NotBlank @Pattern(regexp = "^[A-Z][A-Z0-9_]{2,39}$", message = "use 3-40 capital letters, digits or underscores") String code,
                         @NotBlank @Size(max = 100) String name, @Size(max = 300) String description, List<String> permissions) {}
    public record PermissionsIn(List<String> permissions) {}

    private final JdbcClient jdbc;
    private final AuditService audit;
    public RoleController(JdbcClient jdbc, AuditService audit) { this.jdbc = jdbc; this.audit = audit; }

    @GetMapping("/roles")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> roles() {
        CrmPrincipal.require().need("user.read");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
            SELECT r.id, r.code, r.name, r.description, r.system, (SELECT count(*) FROM identity.user_roles ur WHERE ur.role_id = r.id) AS user_count
            FROM identity.roles r ORDER BY r.system DESC, r.code""").query().listOfRows()) out.add(withPerms(r));
        return out;
    }

    @GetMapping("/permissions")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> permissions() {
        CrmPrincipal.require().need("user.read");
        return Rows.api(jdbc.sql("SELECT * FROM identity.permissions ORDER BY module, code").query().listOfRows());
    }

    @PostMapping("/roles")
    @Transactional
    public ResponseEntity<Map<String, Object>> create(@Valid @RequestBody RoleIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("tenant.admin");
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO identity.roles (id, tenant_id, code, name, description, system) VALUES (:id, platform.current_tenant(), :c, :n, :d, false)")
            .param("id", id).param("c", in.code()).param("n", in.name().trim()).param("d", in.description()).update();
        setPerms(id, in.permissions() == null ? List.of() : in.permissions());
        audit.record("role.created", "role", id, null, Map.of("code", in.code(), "permissions", in.permissions() == null ? List.of() : in.permissions()));
        return ResponseEntity.status(201).body(withPerms(role(id)));
    }

    @PutMapping("/roles/{id}/permissions")
    @Transactional
    public Map<String, Object> setPermissions(@PathVariable UUID id, @RequestBody PermissionsIn in) {
        CrmPrincipal.require().need("tenant.admin");
        Map<String, Object> r = role(id);
        if ("ADMIN".equals(r.get("code"))) throw ApiException.conflict("IMMUTABLE_ROLE", "The ADMIN role cannot be changed");
        List<String> before = permsOf(id);
        setPerms(id, in.permissions() == null ? List.of() : in.permissions());
        audit.record("role.permissions.changed", "role", id, Map.of("permissions", before), Map.of("permissions", in.permissions() == null ? List.of() : in.permissions()));
        return withPerms(role(id));
    }

    @DeleteMapping("/roles/{id}")
    @Transactional
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        CrmPrincipal.require().need("tenant.admin");
        Map<String, Object> r = role(id);
        if (Boolean.TRUE.equals(r.get("system"))) throw ApiException.conflict("SYSTEM_ROLE", "System roles cannot be deleted");
        if (jdbc.sql("SELECT count(*) FROM identity.user_roles WHERE role_id = :id").param("id", id).query(Long.class).single() > 0)
            throw ApiException.conflict("IN_USE", "The role is assigned to users");
        jdbc.sql("DELETE FROM identity.roles WHERE id = :id").param("id", id).update();
        audit.record("role.deleted", "role", id, Map.of("code", String.valueOf(r.get("code"))));
        return ResponseEntity.noContent().build();
    }

    private Map<String, Object> role(UUID id) {
        return jdbc.sql("SELECT id, code, name, description, system, (SELECT count(*) FROM identity.user_roles ur WHERE ur.role_id = id) AS user_count FROM identity.roles WHERE id = :id")
            .param("id", id).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Role"));
    }
    private List<String> permsOf(UUID id) {
        return jdbc.sql("SELECT permission_code FROM identity.role_permissions WHERE role_id = :id ORDER BY 1").param("id", id).query(String.class).list();
    }
    private Map<String, Object> withPerms(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>(Rows.api(r));
        m.put("permissions", permsOf((UUID) r.get("id")));
        return m;
    }
    private void setPerms(UUID id, List<String> perms) {
        for (String c : perms.stream().distinct().toList())
            if (jdbc.sql("SELECT count(*) FROM identity.permissions WHERE code = :c").param("c", c).query(Long.class).single() == 0)
                throw ApiException.invalid("permissions", "unknown permission " + c);
        jdbc.sql("DELETE FROM identity.role_permissions WHERE role_id = :id").param("id", id).update();
        for (String c : perms.stream().distinct().toList())
            jdbc.sql("INSERT INTO identity.role_permissions (role_id, tenant_id, permission_code) VALUES (:id, platform.current_tenant(), :c)").param("id", id).param("c", c).update();
    }
}
