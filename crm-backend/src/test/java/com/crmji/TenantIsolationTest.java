package com.crmji;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Acceptance: automated tests prove cross-tenant data cannot be read or modified (SRS 15 #27). */
class TenantIsolationTest extends ApiTestBase {

    @Test
    void anotherTenantCannotReadChangeOrDeleteRecords() throws Exception {
        Session a = register("Alpha " + uniq()), b = register("Beta " + uniq());
        UUID leadA = lead(a, "Alpha Lead", "alpha@lead.test");
        UUID accountA = account(a, "Alpha Account");
        UUID contactA = post("/api/v1/contacts", a, Map.of("lastName", "Contact", "accountId", accountA.toString())).id();
        UUID oppA = post("/api/v1/opportunities", a, Map.of("name", "Alpha Deal", "accountId", accountA.toString(), "amount", 1000)).id();
        UUID taskA = post("/api/v1/tasks", a, Map.of("subject", "Alpha task")).id();

        for (String path : List.of("/leads/" + leadA, "/accounts/" + accountA, "/contacts/" + contactA, "/opportunities/" + oppA, "/tasks/" + taskA)) {
            assertThat(get("/api/v1" + path, b).status()).as("GET " + path).isEqualTo(404);
            assertThat(delete("/api/v1" + path, b).status()).as("DELETE " + path).isEqualTo(404);
            assertThat(patch("/api/v1" + path, b, Map.of("version", 1, "notes", "x")).status()).as("PATCH " + path).isIn(404, 422);
        }
        for (String list : List.of("leads", "accounts", "contacts", "opportunities", "tasks", "activities")) {
            assertThat(get("/api/v1/" + list, b).body().path("total").asInt()).as("list " + list).isZero();
        }
        // actions on foreign records
        assertThat(post("/api/v1/leads/" + leadA + "/qualify", b, Map.of()).status()).isEqualTo(404);
        assertThat(post("/api/v1/leads/" + leadA + "/convert", b, Map.of()).status()).isEqualTo(404);
        assertThat(get("/api/v1/leads/" + leadA + "/history", b).status()).isEqualTo(404);
        assertThat(post("/api/v1/opportunities/" + oppA + "/stage", b, Map.of("stageId", defaultStage(b, 1).toString())).status()).isEqualTo(404);
        // search never leaks
        Resp s = get("/api/v1/search?q=alpha", b);
        assertThat(s.status()).isEqualTo(200);
        s.body().fields().forEachRemaining(e -> assertThat(e.getValue().size()).as("search " + e.getKey()).isZero());
        // cannot reference another tenant's records
        Resp crossRef = post("/api/v1/opportunities", b, Map.of("name", "Sneaky", "accountId", accountA.toString()));
        assertThat(crossRef.status()).isIn(422, 404);
        assertThat(post("/api/v1/contacts", b, Map.of("lastName", "X", "accountId", accountA.toString())).status()).isIn(422, 404);
        assertThat(post("/api/v1/leads", b, Map.of("name", "Z", "sourceId", UUID.randomUUID().toString())).status()).isEqualTo(422);
        // the records are untouched
        assertThat(get("/api/v1/leads/" + leadA, a).body().path("status").asText()).isEqualTo("NEW");
    }

    @Test
    void clientSuppliedTenantIdIsRejected() throws Exception {
        Session a = register("Gamma " + uniq()), b = register("Delta " + uniq());
        Resp r = post("/api/v1/leads", a, Map.of("name", "Injected", "tenantId", b.tenantId().toString()));
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.body().toString()).contains("tenantId");
        // header / query based tenant hints are ignored: the token decides
        int status = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/leads")
            .header("Authorization", "Bearer " + a.token()).header("X-Tenant-Id", b.tenantId().toString()).param("tenantId", b.tenantId().toString()))
            .andReturn().getResponse().getStatus();
        assertThat(status).isEqualTo(200);
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.leads WHERE tenant_id = ?", Long.class, b.tenantId())).isZero();
    }

    @Test
    void rowLevelSecurityBlocksCrossTenantAccessEvenWithoutApplicationFilters() throws Exception {
        Session a = register("Epsilon " + uniq()), b = register("Zeta " + uniq());
        UUID leadA = lead(a, "RLS Lead", "rls@lead.test");
        // connect exactly like the application does (crm_app) but bypass every service and repository
        DataSource ds = new DriverManagerDataSource("jdbc:postgresql://localhost:5432/crm_test", "crm_app", "CrmApp@123");
        try (Connection c = ds.getConnection()) {
            JdbcTemplate raw = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(c, true));
            assertThat(raw.queryForObject("SELECT count(*) FROM sales.leads", Long.class)).as("no tenant set: fail closed").isZero();
            raw.queryForObject("SELECT set_config('app.tenant_id', ?, false)", String.class, b.tenantId().toString());
            assertThat(raw.queryForObject("SELECT count(*) FROM sales.leads WHERE id = ?", Long.class, leadA)).as("tenant B sees tenant A lead").isZero();
            assertThat(raw.update("UPDATE sales.leads SET name = 'hacked' WHERE id = ?", leadA)).isZero();
            assertThat(raw.update("DELETE FROM sales.leads WHERE id = ?", leadA)).isZero();
            assertThatThrownBy(() -> raw.update("INSERT INTO sales.leads (tenant_id, name) VALUES (?, 'planted')", a.tenantId()))
                .rootCause().hasMessageContaining("row-level security");
            raw.queryForObject("SELECT set_config('app.tenant_id', ?, false)", String.class, a.tenantId().toString());
            assertThat(raw.queryForObject("SELECT count(*) FROM sales.leads WHERE id = ?", Long.class, leadA)).isEqualTo(1L);
        }
        assertThat(owner.queryForObject("SELECT name FROM sales.leads WHERE id = ?", String.class, leadA)).isEqualTo("RLS Lead");
    }

    @Test
    void compositeForeignKeysPreventCrossTenantReferencesAtTheDatabase() throws Exception {
        Session a = register("Eta " + uniq()), b = register("Theta " + uniq());
        UUID accountA = account(a, "Eta Account");
        // as the schema owner (no RLS), a row of tenant B pointing at an account of tenant A must still be impossible
        assertThatThrownBy(() -> owner.update("INSERT INTO sales.contacts (tenant_id, last_name, account_id) VALUES (?, 'Bad', ?)", b.tenantId(), accountA))
            .rootCause().hasMessageContaining("foreign key");
    }

    @Test
    void auditTrailIsAppendOnlyAndTenantScoped() throws Exception {
        Session a = register("Iota " + uniq()), b = register("Kappa " + uniq());
        UUID leadA = lead(a, "Audited Lead", "audit@lead.test");
        patch("/api/v1/leads/" + leadA, a, Map.of("version", 1, "company", "Changed Co"));
        Resp logs = get("/api/v1/audit-logs?entityType=lead&entityId=" + leadA, a);
        assertThat(logs.status()).isEqualTo(200);
        assertThat(logs.body().path("items").findValuesAsText("action")).contains("leads.created", "leads.updated");
        assertThat(get("/api/v1/audit-logs?entityId=" + leadA, b).body().path("total").asInt()).isZero();
        DataSource ds = new DriverManagerDataSource("jdbc:postgresql://localhost:5432/crm_test", "crm_app", "CrmApp@123");
        JdbcTemplate app = new JdbcTemplate(ds);
        assertThatThrownBy(() -> app.update("UPDATE audit.audit_logs SET action = 'x'")).isNotNull();
        assertThatThrownBy(() -> app.update("DELETE FROM audit.audit_logs")).isNotNull();
        assertThatThrownBy(() -> owner.update("UPDATE audit.audit_logs SET action = 'x' WHERE tenant_id = ?", a.tenantId())).rootCause().hasMessageContaining("append-only");
    }
}
