package com.crmji.identity;

import com.crmji.audit.AuditService;
import com.crmji.auth.AuthService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** User administration (SRS 5.2): invite, edit, roles, activate / deactivate. Credentials stay in the identity provider. */
@RestController
@RequestMapping("/api/v1/users")
public class UserController {
    public record InviteRequest(@NotBlank @Email String email, @NotBlank @Size(max = 150) String fullName, @Size(max = 40) String phone,
                                @Size(max = 150) String jobTitle, @NotEmpty List<String> roleCodes) {}
    public record UserPatch(@Size(max = 150) String fullName, @Size(max = 40) String phone, @Size(max = 150) String jobTitle,
                            UUID branchId, UUID departmentId, UUID managerId, Boolean acceptsLeads) {}
    public record RolesRequest(@NotEmpty List<String> roleCodes) {}

    private final JdbcClient jdbc;
    private final AuthService auth;
    private final AuditService audit;
    public UserController(JdbcClient jdbc, AuthService auth, AuditService audit) { this.jdbc = jdbc; this.auth = auth; this.audit = audit; }

    private static final String SELECT = """
        SELECT u.id, u.email, u.full_name, u.phone, u.job_title, u.status, u.branch_id, u.department_id, u.manager_id, u.accepts_leads,
               u.created_at, u.version,
               COALESCE((SELECT array_agg(r.code ORDER BY r.code) FROM identity.user_roles ur JOIN identity.roles r ON r.id = ur.role_id WHERE ur.user_id = u.id), '{}') AS role_codes
        FROM identity.users u""";

    @GetMapping
    @Transactional(readOnly = true)
    public Map<String, Object> list(@RequestParam(required = false) String q, @RequestParam(required = false) String status,
                                    @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        CrmPrincipal.require().need("user.read");
        size = Math.min(200, Math.max(1, size)); page = Math.max(0, page);
        String where = " WHERE (CAST(:q AS text) IS NULL OR lower(u.full_name) LIKE :ql OR lower(u.email) LIKE :ql) AND (CAST(:s AS text) IS NULL OR u.status = CAST(:s AS text))";
        String ql = q == null ? null : "%" + q.toLowerCase().replace("%", "").replace("_", "") + "%";
        long total = jdbc.sql("SELECT count(*) FROM identity.users u" + where).param("q", q).param("ql", ql).param("s", status).query(Long.class).single();
        var rows = jdbc.sql(SELECT + where + " ORDER BY u.full_name LIMIT :l OFFSET :o").param("q", q).param("ql", ql).param("s", status)
            .param("l", size).param("o", (long) page * size).query().listOfRows();
        return Rows.pageOf(Rows.api(rows), page, size, total);
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public Map<String, Object> get(@PathVariable UUID id) {
        CrmPrincipal.require().need("user.read");
        return Rows.api(one(id));
    }

    @PostMapping("/invite")
    @Transactional
    public ResponseEntity<Map<String, Object>> invite(@Valid @RequestBody InviteRequest in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("user.write");
        List<UUID> roleIds = roleIds(in.roleCodes(), p);
        UUID subject = UUID.randomUUID(), userId = UUID.randomUUID();
        String token = auth.createInvitation(subject, in.email());   // duplicate e-mail -> 409
        jdbc.sql("INSERT INTO identity.users (id, tenant_id, idp_subject, email, full_name, phone, job_title, status, created_by, updated_by) VALUES (:id, platform.current_tenant(), :s, :e, :n, :ph, :jt, 'INVITED', :u, :u)")
            .param("id", userId).param("s", subject).param("e", in.email().trim()).param("n", in.fullName().trim()).param("ph", in.phone()).param("jt", in.jobTitle()).param("u", p.userId()).update();
        for (UUID r : roleIds) jdbc.sql("INSERT INTO identity.user_roles (user_id, role_id, tenant_id) VALUES (:u, :r, platform.current_tenant())").param("u", userId).param("r", r).update();
        audit.record("user.invited", "user", userId, null, Map.of("email", in.email(), "roles", in.roleCodes()));
        Map<String, Object> out = new LinkedHashMap<>(Rows.api(one(userId)));
        out.put("inviteToken", token);   // shown once; e-mail delivery arrives with the notification module
        return ResponseEntity.status(201).body(out);
    }

    @PostMapping("/{id}/reinvite")
    @Transactional
    public Map<String, Object> reinvite(@PathVariable UUID id) {
        CrmPrincipal.require().need("user.write");
        Map<String, Object> u = one(id);
        if (!"INVITED".equals(u.get("status"))) throw ApiException.conflict("INVALID_STATE", "Only invited users can be re-invited");
        UUID subject = jdbc.sql("SELECT idp_subject FROM identity.users WHERE id = :id").param("id", id).query(UUID.class).single();
        jdbc.sql("DELETE FROM idp.accounts WHERE id = :s AND status = 'INVITED'").param("s", subject).update();
        String token = auth.createInvitation(subject, (String) u.get("email"));
        audit.record("user.reinvited", "user", id, Map.of());
        return Map.of("inviteToken", token);
    }

    @PatchMapping("/{id}")
    @Transactional
    public Map<String, Object> update(@PathVariable UUID id, @Valid @RequestBody UserPatch in) {
        CrmPrincipal p = CrmPrincipal.require();
        if (!id.equals(p.userId())) p.need("user.write");
        one(id);
        if (in.managerId() != null && in.managerId().equals(id)) throw ApiException.invalid("managerId", "a user cannot report to themselves");
        boolean admin = p.has("user.write");
        jdbc.sql("""
            UPDATE identity.users SET full_name = COALESCE(CAST(:n AS text), full_name), phone = COALESCE(CAST(:ph AS text), phone), job_title = COALESCE(CAST(:jt AS text), job_title),
              branch_id = CASE WHEN :adm THEN COALESCE(:b, branch_id) ELSE branch_id END, department_id = CASE WHEN :adm THEN COALESCE(:d, department_id) ELSE department_id END,
              manager_id = CASE WHEN :adm THEN COALESCE(:m, manager_id) ELSE manager_id END, accepts_leads = CASE WHEN :adm THEN COALESCE(CAST(:al AS boolean), accepts_leads) ELSE accepts_leads END,
              version = version + 1, updated_at = now(), updated_by = :u WHERE id = :id""")
            .param("n", in.fullName()).param("ph", in.phone()).param("jt", in.jobTitle()).param("adm", admin).param("b", in.branchId())
            .param("d", in.departmentId()).param("m", in.managerId()).param("al", in.acceptsLeads()).param("u", p.userId()).param("id", id).update();
        audit.record("user.updated", "user", id, null, Map.of("fullName", String.valueOf(in.fullName())));
        return Rows.api(one(id));
    }

    @PutMapping("/{id}/roles")
    @Transactional
    public Map<String, Object> setRoles(@PathVariable UUID id, @Valid @RequestBody RolesRequest in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("user.write");
        Map<String, Object> before = one(id);
        List<UUID> ids = roleIds(in.roleCodes(), p);
        Object rc = Rows.api(before).get("roleCodes");
        boolean hadAdmin = rc instanceof List<?> l && l.contains("ADMIN");
        if (hadAdmin && !in.roleCodes().contains("ADMIN")) guardLastAdmin(id);
        jdbc.sql("DELETE FROM identity.user_roles WHERE user_id = :u").param("u", id).update();
        for (UUID r : ids) jdbc.sql("INSERT INTO identity.user_roles (user_id, role_id, tenant_id) VALUES (:u, :r, platform.current_tenant())").param("u", id).param("r", r).update();
        audit.record("user.roles.changed", "user", id, Map.of("roles", String.valueOf(before.get("role_codes"))), Map.of("roles", in.roleCodes()));
        return Rows.api(one(id));
    }

    @PostMapping("/{id}/deactivate")
    @Transactional
    public Map<String, Object> deactivate(@PathVariable UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("user.write");
        if (id.equals(p.userId())) throw ApiException.conflict("SELF_DEACTIVATION", "You cannot deactivate your own account");
        Map<String, Object> u = one(id);
        guardLastAdmin(id);
        jdbc.sql("UPDATE identity.users SET status = 'DEACTIVATED', version = version + 1, updated_at = now(), updated_by = :p WHERE id = :id").param("p", p.userId()).param("id", id).update();
        auth.revokeAll(jdbc.sql("SELECT idp_subject FROM identity.users WHERE id = :id").param("id", id).query(UUID.class).single());
        audit.record("user.deactivated", "user", id, Map.of("status", String.valueOf(u.get("status"))), Map.of("status", "DEACTIVATED"));
        return Rows.api(one(id));
    }

    @PostMapping("/{id}/activate")
    @Transactional
    public Map<String, Object> activate(@PathVariable UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("user.write");
        one(id);
        jdbc.sql("""
            UPDATE identity.users u SET status = CASE WHEN (SELECT a.status FROM idp.accounts a WHERE a.id = u.idp_subject) = 'ACTIVE' THEN 'ACTIVE' ELSE 'INVITED' END,
              version = version + 1, updated_at = now(), updated_by = :p WHERE id = :id AND status = 'DEACTIVATED'""").param("p", p.userId()).param("id", id).update();
        audit.record("user.activated", "user", id, Map.of());
        return Rows.api(one(id));
    }

    // ------------------------------------------------------------------ helpers
    private Map<String, Object> one(UUID id) {
        return jdbc.sql(SELECT + " WHERE u.id = :id").param("id", id).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("User"));
    }

    /** Resolve role codes; only a tenant administrator may grant a role that carries administrative power. */
    private List<UUID> roleIds(List<String> codes, CrmPrincipal p) {
        List<UUID> ids = new ArrayList<>();
        for (String c : codes.stream().distinct().toList()) {
            Map<String, Object> r = jdbc.sql("""
                SELECT r.id, EXISTS (SELECT 1 FROM identity.role_permissions rp WHERE rp.role_id = r.id AND rp.permission_code IN ('tenant.admin', 'user.write')) AS powerful
                FROM identity.roles r WHERE r.code = :c""").param("c", c).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> ApiException.invalid("roleCodes", "unknown role " + c));
            if (Boolean.TRUE.equals(r.get("powerful")) && !p.has("tenant.admin")) throw ApiException.forbidden("Only a tenant administrator can grant the role " + c);
            ids.add((UUID) r.get("id"));
        }
        return ids;
    }

    private void guardLastAdmin(UUID userId) {
        long others = jdbc.sql("""
            SELECT count(*) FROM identity.users u JOIN identity.user_roles ur ON ur.user_id = u.id JOIN identity.roles r ON r.id = ur.role_id
            WHERE r.code = 'ADMIN' AND u.status = 'ACTIVE' AND u.id <> :id""").param("id", userId).query(Long.class).single();
        boolean isAdmin = jdbc.sql("SELECT count(*) FROM identity.user_roles ur JOIN identity.roles r ON r.id = ur.role_id WHERE ur.user_id = :id AND r.code = 'ADMIN'")
            .param("id", userId).query(Long.class).single() > 0;
        if (isAdmin && others == 0) throw ApiException.conflict("LAST_ADMIN", "The tenant must keep at least one active administrator");
    }
}
