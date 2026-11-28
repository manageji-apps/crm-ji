package com.crmji;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Acceptance: permissions restrict modules and records (#17), unauthorized calls are rejected and logged (#28). */
class SecurityTest extends ApiTestBase {

    @Test
    void unauthenticatedAndTamperedTokensAreRejectedAndLogged() throws Exception {
        long before = owner.queryForObject("SELECT count(*) FROM audit.audit_logs WHERE action = 'AUTH_REJECTED'", Long.class);
        assertThat(get("/api/v1/leads", null).status()).isEqualTo(401);
        Session a = register("Sec " + uniq());
        String tampered = a.token().substring(0, a.token().length() - 4) + "AAAA";
        assertThat(get("/api/v1/leads", new Session(tampered, null, null, null, null)).status()).isEqualTo(401);
        assertThat(get("/api/v1/leads", new Session("not.a.jwt", null, null, null, null)).status()).isEqualTo(401);
        long after = owner.queryForObject("SELECT count(*) FROM audit.audit_logs WHERE action = 'AUTH_REJECTED'", Long.class);
        assertThat(after - before).isGreaterThanOrEqualTo(3);
    }

    @Test
    void missingPermissionIsForbiddenAndAudited() throws Exception {
        Session admin = register("Perm " + uniq());
        Session exec = addUser(admin, "Sales Exec", "SALES_EXEC");
        Session agent = addUser(admin, "Support Agent", "SUPPORT_AGENT");
        // exec cannot administer users, roles, settings, audit, pipelines
        assertThat(get("/api/v1/users", exec).status()).isEqualTo(403);
        assertThat(post("/api/v1/users/invite", exec, Map.of("email", "x@y.test", "fullName", "X", "roleCodes", List.of("ADMIN"))).status()).isEqualTo(403);
        assertThat(get("/api/v1/audit-logs", exec).status()).isEqualTo(403);
        assertThat(patch("/api/v1/organizations/current", exec, Map.of("name", "Hijack")).status()).isEqualTo(403);
        assertThat(post("/api/v1/branches", exec, Map.of("name", "Branch")).status()).isEqualTo(403);
        assertThat(post("/api/v1/pipelines", exec, Map.of("name", "P", "stages", List.of())).status()).isIn(403, 422);
        // support agent has no lead or opportunity module at all
        assertThat(get("/api/v1/leads", agent).status()).isEqualTo(403);
        assertThat(get("/api/v1/opportunities", agent).status()).isEqualTo(403);
        assertThat(post("/api/v1/accounts", agent, Map.of("name", "No")).status()).isEqualTo(403);
        assertThat(get("/api/v1/accounts", agent).status()).isEqualTo(200);
        assertThat(auditCount(exec.tenantId(), "ACCESS_DENIED")).isGreaterThanOrEqualTo(4);
        // the entry records who tried what
        Map<String, Object> row = owner.queryForMap("SELECT actor_label, outcome FROM audit.audit_logs WHERE tenant_id = ? AND action = 'ACCESS_DENIED' ORDER BY id DESC LIMIT 1", exec.tenantId());
        assertThat(row.get("outcome")).isEqualTo("DENIED");
    }

    @Test
    void recordLevelAccessLimitsUsersToTheirOwnRecords() throws Exception {
        Session admin = register("Scope " + uniq());
        Session e1 = addUser(admin, "Exec One", "SALES_EXEC"), e2 = addUser(admin, "Exec Two", "SALES_EXEC");
        Session mgr = addUser(admin, "Manager", "SALES_MANAGER");
        UUID l1 = lead(e1, "Lead of one", "one@scope.test");
        UUID l2 = lead(e2, "Lead of two", "two@scope.test");
        assertThat(get("/api/v1/leads/" + l1, e1).status()).isEqualTo(200);
        assertThat(get("/api/v1/leads/" + l1, e2).status()).as("other exec").isEqualTo(404);
        assertThat(get("/api/v1/leads", e1).body().path("total").asInt()).isEqualTo(1);
        assertThat(get("/api/v1/leads", mgr).body().path("total").asInt()).isEqualTo(2);
        assertThat(patch("/api/v1/leads/" + l2, e1, Map.of("version", 1, "company", "Stolen")).status()).isEqualTo(404);
        assertThat(delete("/api/v1/leads/" + l2, e1).status()).isEqualTo(403);          // no delete permission at all
        // an exec cannot hand a record to someone else, only a manager can
        assertThat(patch("/api/v1/leads/" + l1, e1, Map.of("version", 1, "ownerId", e2.userId().toString())).status()).isEqualTo(403);
        assertThat(post("/api/v1/leads/" + l1 + "/assign", e1, Map.of("ownerId", e2.userId().toString())).status()).isEqualTo(403);
        assertThat(post("/api/v1/leads/" + l1 + "/assign", mgr, Map.of("ownerId", e2.userId().toString())).status()).isEqualTo(200);
        assertThat(get("/api/v1/leads/" + l1, e1).status()).as("no longer visible after reassignment").isEqualTo(404);
        assertThat(get("/api/v1/leads/" + l1, e2).status()).isEqualTo(200);
        // role-scoped dashboard
        assertThat(get("/api/v1/analytics/dashboards/sales", e2).body().path("scope").path("leads").asText()).isEqualTo("OWN");
        assertThat(get("/api/v1/analytics/dashboards/sales", mgr).body().path("scope").path("leads").asText()).isEqualTo("ALL");
        assertThat(get("/api/v1/analytics/dashboards/sales", e2).body().path("leads").path("openLeads").asInt()).isEqualTo(2);
        assertThat(get("/api/v1/analytics/dashboards/sales", e1).body().path("leads").path("openLeads").asInt()).isEqualTo(0);
    }

    @Test
    void usersAndRolesAreManagedSafely() throws Exception {
        Session admin = register("Users " + uniq());
        Session mgr = addUser(admin, "Team Manager", "SALES_MANAGER");
        // a manager (no tenant.admin) cannot grant powerful roles
        assertThat(post("/api/v1/users/invite", mgr, Map.of("email", "p@x.test", "fullName", "P", "roleCodes", List.of("ADMIN"))).status()).isEqualTo(403);
        // administrator guards
        assertThat(post("/api/v1/users/" + admin.userId() + "/deactivate", admin, Map.of()).status()).isEqualTo(409);
        assertThat(patch("/api/v1/organizations/current", admin, Map.of("name", "Renamed Org")).status()).isEqualTo(200);
        Resp roles = get("/api/v1/roles", admin);
        UUID adminRole = null;
        for (var r : roles.body()) if (r.path("code").asText().equals("ADMIN")) adminRole = UUID.fromString(r.path("id").asText());
        assertThat(put("/api/v1/roles/" + adminRole + "/permissions", admin, Map.of("permissions", List.of("lead.read"))).status()).isEqualTo(409);
        // custom role
        Resp custom = post("/api/v1/roles", admin, Map.of("code", "READER", "name", "Reader", "permissions", List.of("lead.read", "lead.all")));
        assertThat(custom.status()).isEqualTo(201);
        Session reader = addUser(admin, "Reader Person", "READER");
        assertThat(get("/api/v1/leads", reader).status()).isEqualTo(200);
        assertThat(post("/api/v1/leads", reader, Map.of("name", "Nope")).status()).isEqualTo(403);
        // deactivation blocks an already issued token immediately and ends refresh
        assertThat(post("/api/v1/users/" + reader.userId() + "/deactivate", admin, Map.of()).status()).isEqualTo(200);
        assertThat(get("/api/v1/leads", reader).status()).isEqualTo(403);
        assertThat(post("/api/v1/auth/refresh", null, Map.of("refreshToken", reader.refresh())).status()).isEqualTo(401);
        assertThat(post("/api/v1/auth/login", null, Map.of("email", reader.email(), "password", PW)).status()).isEqualTo(200);   // IdP still knows the account...
        // ...but the CRM refuses the user
        Session again = new Session(post("/api/v1/auth/login", null, Map.of("email", reader.email(), "password", PW)).text("accessToken"), null, null, null, reader.email());
        assertThat(get("/api/v1/leads", again).status()).isEqualTo(403);
        assertThat(post("/api/v1/users/" + reader.userId() + "/activate", admin, Map.of()).status()).isEqualTo(200);
        assertThat(get("/api/v1/leads", again).status()).isEqualTo(200);
    }

    @Test
    void loginIsRateLimitedAndRefreshTokensRotate() throws Exception {
        Session admin = register("Login " + uniq());
        for (int i = 0; i < 5; i++) assertThat(post("/api/v1/auth/login", null, Map.of("email", admin.email(), "password", "wrong-password-1")).status()).isEqualTo(401);
        assertThat(post("/api/v1/auth/login", null, Map.of("email", admin.email(), "password", PW)).status()).as("locked after repeated failures").isEqualTo(429);
        owner.update("UPDATE idp.accounts SET locked_until = NULL WHERE lower(email) = lower(?)", admin.email());
        Resp ok = post("/api/v1/auth/login", null, Map.of("email", admin.email(), "password", PW));
        assertThat(ok.status()).isEqualTo(200);
        String r1 = ok.text("refreshToken");
        Resp rotated = post("/api/v1/auth/refresh", null, Map.of("refreshToken", r1));
        assertThat(rotated.status()).isEqualTo(200);
        assertThat(rotated.text("refreshToken")).isNotEqualTo(r1);
        assertThat(post("/api/v1/auth/refresh", null, Map.of("refreshToken", r1)).status()).as("reuse of a rotated token").isEqualTo(401);
        assertThat(post("/api/v1/auth/refresh", null, Map.of("refreshToken", rotated.text("refreshToken"))).status()).as("whole family revoked").isEqualTo(401);
        assertThat(post("/api/v1/auth/login", null, Map.of("email", "nobody@test.example", "password", PW)).status()).isEqualTo(401);
        // weak passwords refused
        assertThat(post("/api/v1/auth/register-tenant", null, Map.of("organizationName", "Weak", "adminName", "W", "email", "w" + uniq() + "@t.example", "password", "short1")).status()).isEqualTo(422);
    }

    private Resp put(String path, Session s, Object body) throws Exception { return send(org.springframework.http.HttpMethod.PUT, path, s, body); }
}
