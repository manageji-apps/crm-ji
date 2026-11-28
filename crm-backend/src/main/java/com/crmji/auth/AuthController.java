package com.crmji.auth;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.Rows;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    public record RegisterRequest(@NotBlank @Size(max = 150) String organizationName, @Size(max = 40) String slug,
                                  @NotBlank @Size(max = 150) String adminName, @NotBlank @Email String email, @NotBlank String password) {}
    public record LoginRequest(@NotBlank String email, @NotBlank String password) {}
    public record RefreshRequest(@NotBlank String refreshToken) {}
    public record InviteAcceptRequest(@NotBlank String token, @NotBlank String password) {}
    public record ChangePasswordRequest(@NotBlank String currentPassword, @NotBlank String newPassword) {}

    private final AuthService auth;
    private final JdbcClient jdbc;
    private final AuditService audit;
    public AuthController(AuthService auth, JdbcClient jdbc, AuditService audit) { this.auth = auth; this.jdbc = jdbc; this.audit = audit; }

    @PostMapping("/register-tenant")
    public ResponseEntity<Map<String, Object>> register(@Valid @RequestBody RegisterRequest r) {
        return ResponseEntity.status(201).body(auth.registerTenant(r.organizationName(), r.slug(), r.adminName(), r.email(), r.password()));
    }
    @PostMapping("/login") public Map<String, Object> login(@Valid @RequestBody LoginRequest r) { return auth.login(r.email(), r.password()); }
    @PostMapping("/refresh") public Map<String, Object> refresh(@Valid @RequestBody RefreshRequest r) { return auth.refresh(r.refreshToken()); }
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@Valid @RequestBody RefreshRequest r) { auth.logout(r.refreshToken()); return ResponseEntity.noContent().build(); }
    @PostMapping("/accept-invite") public Map<String, Object> accept(@Valid @RequestBody InviteAcceptRequest r) { return auth.acceptInvite(r.token(), r.password()); }

    @PostMapping("/change-password")
    public ResponseEntity<Void> change(@Valid @RequestBody ChangePasswordRequest r) {
        CrmPrincipal p = CrmPrincipal.require();
        auth.changePassword(p.subject(), r.currentPassword(), r.newPassword());
        audit.record("PASSWORD_CHANGED", "user", p.userId(), Map.of());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public Map<String, Object> me() {
        CrmPrincipal p = CrmPrincipal.require();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("userId", p.userId()); m.put("email", p.email()); m.put("name", p.name());
        m.put("permissions", p.permissions().stream().sorted().toList());
        List<String> roles = jdbc.sql("SELECT r.code FROM identity.user_roles ur JOIN identity.roles r ON r.id = ur.role_id WHERE ur.user_id = :u ORDER BY r.code")
            .param("u", p.userId()).query(String.class).list();
        m.put("roles", roles);
        m.put("tenant", Rows.api(jdbc.sql("SELECT id, name, slug, plan, locale, timezone, currency FROM platform.tenants").query().singleRow()));
        return m;
    }
}
