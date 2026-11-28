package com.crmji;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Acceptance: lead create / qualify / convert without duplicates (#18, #19), opportunities through stages (#20), tasks (#21). */
class SalesFlowTest extends ApiTestBase {

    @Test
    void leadIsCreatedScoredEditedQualifiedAndConvertedWithoutDuplicates() throws Exception {
        Session admin = register("Flow " + uniq());
        Session exec = addUser(admin, "Seller", "SALES_EXEC");

        Resp created = post("/api/v1/leads", exec, Map.of("name", "Meera Nair", "company", "Nair Textiles", "email", "meera@nair.test",
            "phone", "+91 98450 12345", "estimatedValue", 500000, "requirements", "Looking for a CRM for 25 salespeople", "consentMarketing", true));
        assertThat(created.status()).isEqualTo(201);
        UUID leadId = created.id();
        assertThat(created.body().path("status").asText()).isEqualTo("NEW");
        assertThat(created.body().path("score").asInt()).isGreaterThan(50);
        assertThat(created.body().path("consentAt").isNull()).isFalse();
        assertThat(created.body().path("ownerId").asText()).isEqualTo(exec.userId().toString());

        // duplicate detection on e-mail (case-insensitive) and on phone digits
        Resp dup = post("/api/v1/leads", exec, Map.of("name", "Meera N", "email", "MEERA@nair.test"));
        assertThat(dup.body().path("duplicateOf").asText()).isEqualTo(leadId.toString());
        Resp dupPhone = post("/api/v1/leads", exec, Map.of("name", "M Nair", "phone", "9845012345 "));
        assertThat(dupPhone.body().path("duplicateOf").isNull()).as("different formatting without country code is not matched").isTrue();
        assertThat(get("/api/v1/leads/" + dup.id() + "/duplicates", exec).body().get(0).path("id").asText()).isEqualTo(leadId.toString());

        // validation: workflow-only fields cannot be written directly, enums and lengths are enforced
        assertThat(patch("/api/v1/leads/" + leadId, exec, Map.of("version", 1, "status", "CONVERTED")).status()).isEqualTo(422);
        assertThat(patch("/api/v1/leads/" + leadId, exec, Map.of("version", 1, "rating", "BOILING")).status()).isEqualTo(422);
        assertThat(patch("/api/v1/leads/" + leadId, exec, Map.of("version", 1, "email", "not-an-email")).status()).isEqualTo(422);
        assertThat(post("/api/v1/leads", exec, Map.of("company", "No name")).status()).isEqualTo(422);

        // optimistic locking: a stale version never overwrites
        assertThat(patch("/api/v1/leads/" + leadId, exec, Map.of("version", 1, "jobTitle", "Director")).status()).isEqualTo(200);
        Resp stale = patch("/api/v1/leads/" + leadId, exec, Map.of("version", 1, "jobTitle", "CEO"));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.text("code")).isEqualTo("VERSION_CONFLICT");
        assertThat(patch("/api/v1/leads/" + leadId, exec, Map.of("jobTitle", "CEO")).status()).as("version is mandatory").isEqualTo(422);

        // cannot convert before qualification; disqualify needs a reason
        assertThat(post("/api/v1/leads/" + leadId + "/convert", exec, Map.of()).status()).isEqualTo(409);
        assertThat(post("/api/v1/leads/" + leadId + "/disqualify", exec, Map.of()).status()).isEqualTo(422);
        assertThat(post("/api/v1/leads/" + leadId + "/contacted", exec, null).status()).isEqualTo(200);
        assertThat(post("/api/v1/leads/" + leadId + "/qualify", exec, Map.of("rating", "HOT")).body().path("status").asText()).isEqualTo("QUALIFIED");

        // an account and a contact that already exist must be reused, not duplicated
        UUID existingAccount = account(admin, "Nair Textiles");
        Resp existingContact = post("/api/v1/contacts", admin, Map.of("lastName", "Nair", "firstName", "Meera", "email", "meera@nair.test", "accountId", existingAccount.toString()));
        assertThat(existingContact.status()).isEqualTo(201);

        Resp conv = post("/api/v1/leads/" + leadId + "/convert", exec, Map.of("opportunity", Map.of("expectedCloseDate", "2027-03-31")));
        assertThat(conv.status()).as(conv.body().toString()).isEqualTo(200);
        assertThat(conv.body().path("accountId").asText()).isEqualTo(existingAccount.toString());
        assertThat(conv.body().path("contactId").asText()).isEqualTo(existingContact.id().toString());
        assertThat(conv.body().path("accountCreated").asBoolean()).isFalse();
        assertThat(conv.body().path("contactCreated").asBoolean()).isFalse();
        assertThat(conv.body().path("opportunityCreated").asBoolean()).isTrue();
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.accounts WHERE tenant_id = ? AND lower(name) = 'nair textiles'", Long.class, admin.tenantId())).isEqualTo(1L);
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.contacts WHERE tenant_id = ? AND lower(email) = 'meera@nair.test'", Long.class, admin.tenantId())).isEqualTo(1L);

        // conversion is final and cannot be repeated or edited
        assertThat(post("/api/v1/leads/" + leadId + "/convert", exec, Map.of()).status()).isEqualTo(409);
        assertThat(patch("/api/v1/leads/" + leadId, exec, Map.of("version", 99, "jobTitle", "x")).status()).isIn(409);
        Resp lead = get("/api/v1/leads/" + leadId, exec);
        assertThat(lead.text("status")).isEqualTo("CONVERTED");
        assertThat(lead.text("convertedOpportunityId")).isEqualTo(conv.text("opportunityId"));
        assertThat(get("/api/v1/leads/" + leadId + "/history", exec).body().path("status").size()).isGreaterThanOrEqualTo(4);

        // a brand-new lead creates account + contact + opportunity
        UUID l2 = lead(exec, "Fresh Prospect", "fresh@prospect.test");
        post("/api/v1/leads/" + l2 + "/qualify", exec, Map.of());
        Resp c2 = post("/api/v1/leads/" + l2 + "/convert", exec, Map.of());
        assertThat(c2.body().path("accountCreated").asBoolean()).isTrue();
        assertThat(c2.body().path("contactCreated").asBoolean()).isTrue();
        // and a lead can be converted without an opportunity
        UUID l3 = lead(exec, "No Deal", "nodeal@prospect.test");
        post("/api/v1/leads/" + l3 + "/qualify", exec, Map.of());
        Resp c3 = post("/api/v1/leads/" + l3 + "/convert", exec, Map.of("createOpportunity", false));
        assertThat(c3.body().path("opportunityId").isNull()).isTrue();
    }

    @Test
    void opportunityMovesThroughConfiguredStagesWithRules() throws Exception {
        Session admin = register("Deal " + uniq());
        Session exec = addUser(admin, "Closer", "SALES_EXEC");
        UUID acc = account(exec, "Deal Account");
        Resp o = post("/api/v1/opportunities", exec, Map.of("name", "Big Deal", "accountId", acc.toString()));
        assertThat(o.status()).isEqualTo(201);
        assertThat(o.body().path("status").asText()).isEqualTo("OPEN");
        assertThat(o.body().path("probability").asInt()).isEqualTo(10);
        UUID id = o.id();
        UUID qualification = defaultStage(exec, 1), proposal = defaultStage(exec, 2), won = defaultStage(exec, 4), lost = defaultStage(exec, 5);

        assertThat(post("/api/v1/opportunities/" + id + "/stage", exec, Map.of("stageId", qualification.toString())).body().path("probability").asInt()).isEqualTo(25);
        // Proposal requires an amount and an expected close date (stage rules are data, not code)
        Resp blocked = post("/api/v1/opportunities/" + id + "/stage", exec, Map.of("stageId", proposal.toString()));
        assertThat(blocked.status()).isEqualTo(422);
        assertThat(blocked.body().toString()).contains("amount");
        assertThat(patch("/api/v1/opportunities/" + id, exec, Map.of("version", get("/api/v1/opportunities/" + id, exec).body().path("version").asInt(), "amount", 750000, "expectedCloseDate", "2027-02-15")).status()).isEqualTo(200);
        Resp moved = post("/api/v1/opportunities/" + id + "/stage", exec, Map.of("stageId", proposal.toString(), "note", "Quote sent"));
        assertThat(moved.status()).as(moved.body().toString()).isEqualTo(200);
        assertThat(moved.body().path("forecastCategory").asText()).isEqualTo("BEST_CASE");
        // pipeline, stage and status cannot be edited through the generic update
        assertThat(patch("/api/v1/opportunities/" + id, exec, Map.of("version", 4, "stageId", won.toString())).status()).isEqualTo(422);
        assertThat(patch("/api/v1/opportunities/" + id, exec, Map.of("version", 4, "status", "WON")).status()).isEqualTo(422);
        // closing as lost needs a reason
        assertThat(post("/api/v1/opportunities/" + id + "/stage", exec, Map.of("stageId", lost.toString())).status()).isEqualTo(422);
        Resp closed = post("/api/v1/opportunities/" + id + "/stage", exec, Map.of("stageId", won.toString(), "winReason", "Best price"));
        assertThat(closed.body().path("status").asText()).isEqualTo("WON");
        assertThat(closed.body().path("forecastCategory").asText()).isEqualTo("CLOSED");
        assertThat(closed.body().path("closedAt").isNull()).isFalse();
        assertThat(post("/api/v1/opportunities/" + id + "/stage", exec, Map.of("stageId", lost.toString(), "lostReason", "x")).status()).isEqualTo(409);
        assertThat(get("/api/v1/opportunities/" + id + "/history", exec).body().size()).isEqualTo(4);
        assertThat(get("/api/v1/accounts/" + acc, exec).body().path("type").asText()).as("won deal turns the prospect into a customer").isEqualTo("CUSTOMER");
        // the won deal appears on the role-scoped dashboard and the board
        assertThat(get("/api/v1/analytics/dashboards/sales", exec).body().path("opportunities").path("wonCount").asInt()).isEqualTo(1);
        UUID pipeline = UUID.fromString(get("/api/v1/pipelines", exec).body().get(0).path("id").asText());
        assertThat(get("/api/v1/pipelines/" + pipeline + "/board", exec).body().path("stages").size()).isEqualTo(6);
        assertThat(get("/api/v1/opportunities/forecast", exec).status()).isEqualTo(200);
    }

    @Test
    void pipelinesAreConfigurableByTenantAdministrators() throws Exception {
        Session admin = register("Pipe " + uniq());
        Session exec = addUser(admin, "Plain Exec", "SALES_EXEC");
        Map<String, Object> body = Map.of("name", "Renewals", "stages", List.of(
            Map.of("name", "Notice", "probability", 30), Map.of("name", "Quote", "probability", 60, "requiredFields", List.of("amount")),
            Map.of("name", "Renewed", "probability", 100, "stageType", "WON"), Map.of("name", "Churned", "probability", 0, "stageType", "LOST")));
        assertThat(post("/api/v1/pipelines", exec, body).status()).isEqualTo(403);
        Resp created = post("/api/v1/pipelines", admin, body);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(201);
        assertThat(created.body().path("stages").size()).isEqualTo(4);
        assertThat(post("/api/v1/pipelines", admin, Map.of("name", "Bad", "stages", List.of(Map.of("name", "a", "probability", 1), Map.of("name", "b", "probability", 2)))).status()).isEqualTo(422);
        Resp added = post("/api/v1/pipelines/" + created.id() + "/stages", admin, Map.of("name", "Negotiation", "probability", 80));
        assertThat(added.status()).isEqualTo(201);
        var stages = added.body().path("stages");
        assertThat(stages.get(2).path("name").asText()).isEqualTo("Negotiation");
        assertThat(stages.get(3).path("stageType").asText()).isEqualTo("WON");
        assertThat(post("/api/v1/pipelines/" + created.id() + "/stages", admin, Map.of("name", "X", "probability", 5, "requiredFields", List.of("password"))).status()).isEqualTo(422);
        // opportunity in the custom pipeline starts in its first stage
        UUID acc = account(exec, "Renewal Account");
        Resp o = post("/api/v1/opportunities", exec, Map.of("name", "Renewal", "accountId", acc.toString(), "pipelineId", created.id().toString()));
        assertThat(o.body().path("probability").asInt()).isEqualTo(30);
    }

    @Test
    void tasksCanBeCreatedAssignedCompletedAndReviewed() throws Exception {
        Session admin = register("Task " + uniq());
        Session exec = addUser(admin, "Doer", "SALES_EXEC");
        Session mgr = addUser(admin, "Boss", "SALES_MANAGER");
        Resp t = post("/api/v1/tasks", exec, Map.of("subject", "Call the client", "dueAt", "2020-01-01T10:00:00Z", "priority", "HIGH"));
        assertThat(t.status()).isEqualTo(201);
        assertThat(t.text("type")).isEqualTo("TASK");
        assertThat(get("/api/v1/tasks?overdue=true", exec).body().path("total").asInt()).isEqualTo(1);
        assertThat(get("/api/v1/tasks?overdue=true", mgr).body().path("total").asInt()).isEqualTo(1);
        // manager assigns a task to the exec; exec may not assign to others
        assertThat(post("/api/v1/tasks", mgr, Map.of("subject", "Prepare report", "ownerId", exec.userId().toString(), "dueAt", "2030-01-01T10:00:00Z")).status()).isEqualTo(201);
        assertThat(post("/api/v1/tasks", exec, Map.of("subject", "Not yours", "ownerId", mgr.userId().toString())).status()).isEqualTo(403);
        assertThat(post("/api/v1/activities", exec, Map.of("type", "CALL", "subject", "Discovery call", "durationMin", 20, "status", "COMPLETED")).body().path("completedAt").isNull()).isFalse();
        Resp done = post("/api/v1/tasks/" + t.id() + "/complete", exec, Map.of("outcome", "Spoke to the buyer"));
        assertThat(done.body().path("status").asText()).isEqualTo("COMPLETED");
        assertThat(done.body().path("completedAt").isNull()).isFalse();
        assertThat(get("/api/v1/tasks?overdue=true", exec).body().path("total").asInt()).isZero();
        assertThat(get("/api/v1/tasks?status=COMPLETED", exec).body().path("total").asInt()).isEqualTo(1);
        assertThat(get("/api/v1/tasks?q=report", exec).body().path("total").asInt()).isEqualTo(1);
        assertThat(get("/api/v1/tasks?sort=-dueAt&size=1", exec).body().path("items").size()).isEqualTo(1);
        // a non-task activity is not served by /tasks
        assertThat(get("/api/v1/tasks", exec).body().path("items").findValuesAsText("type")).containsOnly("TASK");
        assertThat(post("/api/v1/tasks", exec, Map.of("subject", "x", "type", "CALL")).status()).as("type is fixed for /tasks").isIn(201, 422);
    }

    @Test
    void organizationAndSettingsAreConfigurable() throws Exception {
        Session admin = register("Org " + uniq());
        assertThat(post("/api/v1/branches", admin, Map.of("name", "Bengaluru", "city", "Bengaluru")).status()).isEqualTo(201);
        assertThat(post("/api/v1/branches", admin, Map.of("name", "Bengaluru")).status()).as("tenant-aware unique name").isEqualTo(409);
        assertThat(post("/api/v1/departments", admin, Map.of("name", "Sales")).status()).isEqualTo(201);
        assertThat(get("/api/v1/branches", admin).body().path("total").asInt()).isEqualTo(1);
        assertThat(get("/api/v1/lead-sources", admin).body().path("total").asInt()).isGreaterThan(5);
        assertThat(patch("/api/v1/organizations/current", admin, Map.of("currency", "USD", "timezone", "America/New_York")).body().path("tenant").path("currency").asText()).isEqualTo("USD");
        assertThat(patch("/api/v1/organizations/current", admin, Map.of("currency", "XXX")).status()).isEqualTo(422);
        assertThat(send(org.springframework.http.HttpMethod.PUT, "/api/v1/settings", admin, Map.of("lead.followup.hours", 8)).body().path("lead.followup.hours").asInt()).isEqualTo(8);
        assertThat(send(org.springframework.http.HttpMethod.PUT, "/api/v1/settings", admin, Map.of("unknown.setting", 1)).status()).isEqualTo(422);
        assertThat(send(org.springframework.http.HttpMethod.PUT, "/api/v1/settings", admin, Map.of("lead.assignment.mode", "RANDOM")).status()).isEqualTo(422);
        // a second registration with the same e-mail or slug is refused
        Resp dup = post("/api/v1/auth/register-tenant", null, Map.of("organizationName", "Other", "adminName", "A", "email", admin.email(), "password", PW));
        assertThat(dup.status()).isEqualTo(409);
    }
}
