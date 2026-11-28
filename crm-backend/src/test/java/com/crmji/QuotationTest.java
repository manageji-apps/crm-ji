package com.crmji;

import com.crmji.integration.OutboxDispatcher;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** Acceptance criterion 9: quotation approval follows tenant-configured rules and records the decision (plus 20: audit of approvals). */
class QuotationTest extends ApiTestBase {
    @Autowired OutboxDispatcher dispatcher;

    private UUID opportunity(Session s) throws Exception {
        UUID acc = account(s, "Quote Account " + uniq());
        Resp o = post("/api/v1/opportunities", s, Map.of("name", "Deal " + uniq(), "accountId", acc.toString(), "amount", 1000));
        assertThat(o.status()).as(o.body().toString()).isEqualTo(201);
        return o.id();
    }
    private UUID product(Session admin, String sku, String price, String tax) throws Exception {
        Resp r = post("/api/v1/products", admin, Map.of("sku", sku + "-" + uniq(), "name", "Product " + sku, "unitPrice", price, "taxRate", tax));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return r.id();
    }
    private Map<String, Object> line(String desc, Object qty, Object price, Object disc) {
        return Map.of("description", desc, "quantity", qty, "unitPrice", price, "discountPct", disc, "taxRate", 18);
    }
    private Resp quote(Session s, UUID opp, List<Map<String, Object>> lines) throws Exception {
        return post("/api/v1/quotations", s, Map.of("name", "Proposal " + uniq(), "opportunityId", opp.toString(), "lines", lines));
    }
    private Resp submit(Session s, Resp q) throws Exception {
        return post("/api/v1/quotations/" + q.id() + "/submit", s, Map.of("version", q.body().path("version").asInt()));
    }
    private Resp reload(Session s, UUID id) throws Exception { return get("/api/v1/quotations/" + id, s); }

    @Test
    void totalsAreComputedOnTheServerAndClientTotalsAreIgnored() throws Exception {
        Session admin = register("Calc Org " + uniq());
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        UUID opp = opportunity(exec);
        UUID prod = product(admin, "SKU", "1000.00", "18");
        Resp r = post("/api/v1/quotations", exec, Map.of("name", "Calc", "opportunityId", opp.toString(), "total", 1, "subtotal", 1, "status", "APPROVED",
            "lines", List.of(Map.of("productId", prod.toString(), "quantity", 3, "discountPct", 10), line("Custom work", 2.5, 99.99, 0))));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        // line 1: 3 x 1000 = 3000, 10% off = 300, net 2700, tax 18% = 486, total 3186
        // line 2: 2.5 x 99.99 = 249.975 -> 249.98 (half up), no discount, tax 18% = 45.00 (44.9964), total 294.98
        assertThat(r.body().path("subtotal").decimalValue()).isEqualByComparingTo("3249.98");
        assertThat(r.body().path("discountTotal").decimalValue()).isEqualByComparingTo("300.00");
        assertThat(r.body().path("taxTotal").decimalValue()).isEqualByComparingTo("531.00");
        assertThat(r.body().path("total").decimalValue()).isEqualByComparingTo("3480.98");
        assertThat(r.body().path("maxDiscountPct").decimalValue()).isEqualByComparingTo("10.00");
        assertThat(r.body().path("status").asText()).as("client cannot choose the status").isEqualTo("DRAFT");
        assertThat(r.text("number")).matches("Q-\\d{4}-\\d{5}");
        assertThat(r.body().path("lines").get(0).path("description").asText()).isEqualTo("Product SKU");
        assertThat(r.body().path("lines").get(0).path("taxRate").decimalValue()).as("tax defaults from the product").isEqualByComparingTo("18");
        // numbers are sequential per tenant
        Resp r2 = quote(exec, opp, List.of(line("x", 1, 10, 0)));
        assertThat(r2.text("number")).isNotEqualTo(r.text("number"));
    }

    @Test
    void invalidLinesAreRejected() throws Exception {
        Session admin = register("Invalid Org " + uniq());
        UUID opp = opportunity(admin);
        assertThat(quote(admin, opp, List.of(line("zero qty", 0, 10, 0))).status()).isEqualTo(422);
        assertThat(quote(admin, opp, List.of(line("neg price", 1, -5, 0))).status()).isEqualTo(422);
        assertThat(quote(admin, opp, List.of(line("discount", 1, 5, 101))).status()).isEqualTo(422);
        assertThat(quote(admin, opp, List.of(line("huge", 999999999, "9999999999999.99", 0))).status()).isEqualTo(422);
        assertThat(post("/api/v1/quotations", admin, Map.of("name", "x", "opportunityId", opp.toString(), "lines", List.of(Map.of("quantity", 1, "unitPrice", 5)))).status())
            .as("description or product required").isEqualTo(422);
        assertThat(post("/api/v1/quotations", admin, Map.of("name", "", "opportunityId", opp.toString())).status()).isEqualTo(422);
        // a quotation without lines can be saved as a draft but not submitted
        Resp empty = post("/api/v1/quotations", admin, Map.of("name", "Empty", "opportunityId", opp.toString()));
        assertThat(empty.status()).isEqualTo(201);
        assertThat(submit(admin, empty).status()).isEqualTo(422);
    }

    @Test
    void quotationWithoutMatchingRuleIsApprovedAutomatically() throws Exception {
        Session admin = register("Auto Org " + uniq());
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        Resp q = quote(exec, opportunity(exec), List.of(line("Small job", 1, 5000, 5)));
        Resp s = submit(exec, q);
        assertThat(s.status()).as(s.body().toString()).isEqualTo(200);
        assertThat(s.text("status")).isEqualTo("APPROVED");
        assertThat(s.body().path("approvals").get(0).path("summary").asText()).contains("No approval rule");
        assertThat(auditCount(admin.tenantId(), "quotation.approved")).isEqualTo(1);
    }

    @Test
    void discountRuleRoutesToTheManagerWhoDecidesAndTheDecisionIsRecorded() throws Exception {
        Session admin = register("Approval Org " + uniq());
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        Session mgr = addUser(admin, "Manager", "SALES_MANAGER");
        Resp q = quote(exec, opportunity(exec), List.of(line("Discounted", 10, 1000, 20)));
        Resp path = get("/api/v1/quotations/" + q.id() + "/approval-path", exec);
        assertThat(path.body().path("steps").size()).isEqualTo(1);
        assertThat(path.body().path("steps").get(0).path("approverRole").asText()).isEqualTo("SALES_MANAGER");

        Resp s = submit(exec, q);
        assertThat(s.text("status")).isEqualTo("PENDING_APPROVAL");
        assertThat(s.body().path("approvals").get(0).path("steps").get(0).path("status").asText()).isEqualTo("PENDING");

        // the seller cannot approve (no permission), the admin may not decide a step assigned to another role
        assertThat(post("/api/v1/quotations/" + q.id() + "/approve", exec, Map.of()).status()).isEqualTo(403);
        assertThat(post("/api/v1/quotations/" + q.id() + "/approve", admin, Map.of()).status()).as("ADMIN does not hold SALES_MANAGER").isEqualTo(403);
        // inbox shows it to the manager only
        assertThat(get("/api/v1/approvals/inbox", mgr).body().size()).isEqualTo(1);
        assertThat(get("/api/v1/approvals/inbox", mgr).body().get(0).path("number").asText()).isEqualTo(q.text("number"));
        assertThat(get("/api/v1/approvals/inbox", admin).body().size()).isZero();
        // the quotation is frozen while pending
        Resp locked = send(org.springframework.http.HttpMethod.PUT, "/api/v1/quotations/" + q.id(), exec, Map.of("name", "sneaky", "version", s.body().path("version").asInt()));
        assertThat(locked.status()).isEqualTo(409);
        assertThat(locked.text("code")).isEqualTo("QUOTATION_LOCKED");
        assertThat(post("/api/v1/quotations/" + q.id() + "/send", exec, Map.of()).text("code")).isEqualTo("NOT_APPROVED");

        Resp ok = post("/api/v1/quotations/" + q.id() + "/approve", mgr, Map.of("comment", "Fine for a strategic account"));
        assertThat(ok.status()).as(ok.body().toString()).isEqualTo(200);
        assertThat(ok.text("status")).isEqualTo("APPROVED");
        var step = ok.body().path("approvals").get(0).path("steps").get(0);
        assertThat(step.path("status").asText()).isEqualTo("APPROVED");
        assertThat(step.path("decidedByName").asText()).isEqualTo("Manager");
        assertThat(step.path("comment").asText()).contains("strategic");
        assertThat(get("/api/v1/approvals/inbox", mgr).body().size()).isZero();
        // a second decision on the same step is refused
        assertThat(post("/api/v1/quotations/" + q.id() + "/approve", mgr, Map.of()).status()).isEqualTo(409);

        // the full trail is in the audit log, with actor and outcome
        assertThat(auditCount(admin.tenantId(), "quotation.submitted")).isEqualTo(1);
        assertThat(auditCount(admin.tenantId(), "quotation.step.approved")).isEqualTo(1);
        assertThat(auditCount(admin.tenantId(), "quotation.approved")).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT actor_label FROM audit.audit_logs WHERE tenant_id = ? AND action = 'quotation.step.approved'", String.class, admin.tenantId()))
            .isEqualTo(mgr.email());

        // approved -> sent -> accepted
        Resp sent = post("/api/v1/quotations/" + q.id() + "/send", exec, Map.of());
        assertThat(sent.text("status")).isEqualTo("SENT");
        assertThat(post("/api/v1/quotations/" + q.id() + "/accept", exec, Map.of()).text("status")).isEqualTo("ACCEPTED");
        assertThat(post("/api/v1/quotations/" + q.id() + "/revise", exec, Map.of()).status()).as("accepted quotation is final").isEqualTo(409);
    }

    @Test
    void largeQuotationNeedsTwoOrderedStepsAndNobodyApprovesTwice() throws Exception {
        Session admin = register("Chain Org " + uniq());
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        Session mgr = addUser(admin, "Manager", "SALES_MANAGER");
        Session admin2 = addUser(admin, "Second Admin", "ADMIN");
        Resp q = quote(exec, opportunity(exec), List.of(line("Big", 1, 2000000, 20)));   // matches both default rules
        Resp path = get("/api/v1/quotations/" + q.id() + "/approval-path", exec);
        assertThat(path.body().path("steps").size()).as("SALES_MANAGER is asked once, then ADMIN").isEqualTo(2);
        Resp s = submit(exec, q);
        assertThat(s.text("status")).isEqualTo("PENDING_APPROVAL");

        // step 2 (ADMIN) cannot jump the queue
        assertThat(post("/api/v1/quotations/" + q.id() + "/approve", admin2, Map.of()).status()).isEqualTo(403);
        assertThat(get("/api/v1/approvals/inbox", admin2).body().size()).isZero();
        assertThat(post("/api/v1/quotations/" + q.id() + "/approve", mgr, Map.of("comment", "ok")).text("status")).isEqualTo("PENDING_APPROVAL");
        assertThat(get("/api/v1/approvals/inbox", admin2).body().size()).as("step 2 is now open").isEqualTo(1);
        assertThat(post("/api/v1/quotations/" + q.id() + "/approve", mgr, Map.of()).status()).as("manager's role no longer matches").isEqualTo(403);
        Resp done = post("/api/v1/quotations/" + q.id() + "/approve", admin2, Map.of("comment", "approved"));
        assertThat(done.text("status")).isEqualTo("APPROVED");
        assertThat(done.body().path("approvals").get(0).path("status").asText()).isEqualTo("APPROVED");
    }

    @Test
    void rejectionNeedsAReasonCancelsLaterStepsAndAllowsResubmission() throws Exception {
        Session admin = register("Reject Org " + uniq());
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        Session mgr = addUser(admin, "Manager", "SALES_MANAGER");
        Resp q = quote(exec, opportunity(exec), List.of(line("Large", 1, 3000000, 0)));
        submit(exec, q);
        assertThat(post("/api/v1/quotations/" + q.id() + "/reject", mgr, Map.of()).status()).as("reason is mandatory").isEqualTo(422);
        Resp rej = post("/api/v1/quotations/" + q.id() + "/reject", mgr, Map.of("comment", "Margin too thin"));
        assertThat(rej.text("status")).isEqualTo("REJECTED");
        var steps = rej.body().path("approvals").get(0).path("steps");
        assertThat(steps.get(0).path("status").asText()).isEqualTo("REJECTED");
        assertThat(steps.get(1).path("status").asText()).isEqualTo("CANCELLED");
        assertThat(auditCount(admin.tenantId(), "quotation.rejected")).isEqualTo(1);

        // rejected quotations are editable again; editing returns them to draft, and resubmission starts a new request
        Resp edit = send(org.springframework.http.HttpMethod.PUT, "/api/v1/quotations/" + q.id(), exec,
            Map.of("version", rej.body().path("version").asInt(), "lines", List.of(line("Smaller", 1, 20000, 0))));
        assertThat(edit.status()).as(edit.body().toString()).isEqualTo(200);
        assertThat(edit.text("status")).isEqualTo("DRAFT");
        Resp again = submit(exec, edit);
        assertThat(again.text("status")).as("below every threshold now").isEqualTo("APPROVED");
        assertThat(again.body().path("approvals").size()).as("history of both submissions is kept").isEqualTo(2);
    }

    @Test
    void submitterCannotApproveOwnQuotationUnlessTheTenantAllowsIt() throws Exception {
        Session admin = register("Self Org " + uniq());
        Session mgr = addUser(admin, "Solo Manager", "SALES_MANAGER");
        Resp q = quote(mgr, opportunity(mgr), List.of(line("Discounted", 1, 1000, 30)));
        // the only SALES_MANAGER is the submitter, so submission is refused up front instead of getting stuck
        Resp blocked = submit(mgr, q);
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(blocked.text("code")).isEqualTo("NO_APPROVER");

        Session mgr2 = addUser(admin, "Other Manager", "SALES_MANAGER");
        assertThat(submit(mgr, q).text("status")).isEqualTo("PENDING_APPROVAL");
        Resp self = post("/api/v1/quotations/" + q.id() + "/approve", mgr, Map.of());
        assertThat(self.status()).as("segregation of duties").isEqualTo(403);
        assertThat(get("/api/v1/approvals/inbox", mgr).body().size()).isZero();
        assertThat(post("/api/v1/quotations/" + q.id() + "/approve", mgr2, Map.of()).text("status")).isEqualTo("APPROVED");

        // an administrator may explicitly allow self-approval for a small team
        assertThat(send(org.springframework.http.HttpMethod.PUT, "/api/v1/settings", admin, Map.of("quote.approval.self_approval", true)).status()).isEqualTo(200);
        Resp q2 = quote(mgr, opportunity(mgr), List.of(line("Discounted again", 1, 1000, 30)));
        assertThat(submit(mgr, q2).text("status")).isEqualTo("PENDING_APPROVAL");
        assertThat(post("/api/v1/quotations/" + q2.id() + "/approve", mgr, Map.of()).text("status")).isEqualTo("APPROVED");
    }

    @Test
    void submitterCanRecallAndApprovedQuotationCanBeRevisedButMustBeApprovedAgain() throws Exception {
        Session admin = register("Recall Org " + uniq());
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        Session mgr = addUser(admin, "Manager", "SALES_MANAGER");
        Resp q = quote(exec, opportunity(exec), List.of(line("Discounted", 1, 1000, 25)));
        submit(exec, q);
        Resp rec = post("/api/v1/quotations/" + q.id() + "/recall", exec, Map.of());
        assertThat(rec.text("status")).isEqualTo("DRAFT");
        assertThat(rec.body().path("approvals").get(0).path("status").asText()).isEqualTo("RECALLED");
        assertThat(post("/api/v1/quotations/" + q.id() + "/approve", mgr, Map.of()).status()).as("nothing left to approve").isEqualTo(409);
        assertThat(get("/api/v1/approvals/inbox", mgr).body().size()).isZero();

        Resp s = submit(exec, rec);
        Resp approved = post("/api/v1/quotations/" + q.id() + "/approve", mgr, Map.of());
        assertThat(approved.text("status")).isEqualTo("APPROVED");
        // the approved content cannot be edited in place...
        assertThat(send(org.springframework.http.HttpMethod.PUT, "/api/v1/quotations/" + q.id(), exec,
            Map.of("version", approved.body().path("version").asInt(), "lines", List.of(line("Bait and switch", 1, 1, 0)))).status()).isEqualTo(409);
        // ...revising reopens it and invalidates the earlier approval
        Resp rev = post("/api/v1/quotations/" + q.id() + "/revise", exec, Map.of());
        assertThat(rev.text("status")).isEqualTo("DRAFT");
        assertThat(rev.body().path("approvals").get(0).path("status").asText()).isEqualTo("SUPERSEDED");
        assertThat(post("/api/v1/quotations/" + q.id() + "/send", exec, Map.of()).status()).isEqualTo(409);
        assertThat(auditCount(admin.tenantId(), "quotation.revised")).isEqualTo(1);
        assertThat(auditCount(admin.tenantId(), "quotation.recalled")).isEqualTo(1);
    }

    @Test
    void approvalRulesAreConfigurableByAdministratorsOnly() throws Exception {
        Session admin = register("Rules Org " + uniq());
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        Session mgr = addUser(admin, "Manager", "SALES_MANAGER");
        assertThat(get("/api/v1/approval-rules", admin).body().size()).as("two default rules").isEqualTo(2);
        Map<String, Object> rule = Map.of("name", "Any quote over 50k", "minTotal", 50000, "steps", List.of("SALES_MANAGER"));
        assertThat(post("/api/v1/approval-rules", exec, rule).status()).isEqualTo(403);
        assertThat(post("/api/v1/approval-rules", mgr, rule).status()).as("managers decide, they do not configure").isEqualTo(403);
        Resp created = post("/api/v1/approval-rules", admin, rule);
        assertThat(created.status()).as(created.body().toString()).isEqualTo(201);
        assertThat(post("/api/v1/approval-rules", admin, rule).status()).as("names are unique").isEqualTo(409);
        assertThat(post("/api/v1/approval-rules", admin, Map.of("name", "Bad", "steps", List.of("NO_SUCH_ROLE"))).status()).isEqualTo(422);
        assertThat(post("/api/v1/approval-rules", admin, Map.of("name", "None", "steps", List.of())).status()).isEqualTo(422);
        assertThat(post("/api/v1/approval-rules", admin, Map.of("name", "Dup", "steps", List.of("ADMIN", "ADMIN"))).status()).isEqualTo(422);

        // the new rule takes effect immediately: 60k with no discount now needs a manager
        Resp q = quote(exec, opportunity(exec), List.of(line("60k", 1, 60000, 0)));
        assertThat(get("/api/v1/quotations/" + q.id() + "/approval-path", exec).body().path("required").asBoolean()).isTrue();
        // deactivating it takes it away again; an update needs the current version
        Map<String, Object> off = Map.of("name", "Any quote over 50k", "minTotal", 50000, "active", false, "steps", List.of("SALES_MANAGER"));
        assertThat(send(org.springframework.http.HttpMethod.PUT, "/api/v1/approval-rules/" + created.id(), admin, off).status()).as("version required").isEqualTo(422);
        Map<String, Object> offV = new java.util.HashMap<>(off); offV.put("version", created.body().path("version").asInt());
        assertThat(send(org.springframework.http.HttpMethod.PUT, "/api/v1/approval-rules/" + created.id(), admin, offV).status()).isEqualTo(200);
        assertThat(get("/api/v1/quotations/" + q.id() + "/approval-path", exec).body().path("required").asBoolean()).isFalse();
        assertThat(auditCount(admin.tenantId(), "approval-rule.created")).isEqualTo(1);
        assertThat(auditCount(admin.tenantId(), "approval-rule.updated")).isEqualTo(1);
        assertThat(delete("/api/v1/approval-rules/" + created.id(), admin).status()).isEqualTo(204);
    }

    @Test
    void quotationsRespectOwnershipAndTenantBoundaries() throws Exception {
        Session admin = register("Scope Org " + uniq());
        Session a = addUser(admin, "Seller A", "SALES_EXEC"), b = addUser(admin, "Seller B", "SALES_EXEC");
        Session other = register("Other Org " + uniq());
        Resp q = quote(a, opportunity(a), List.of(line("Mine", 1, 100, 0)));
        assertThat(reload(a, q.id()).status()).isEqualTo(200);
        quote(a, opportunity(a), List.of(line("Second", 1, 100, 0)));
        Resp page2 = get("/api/v1/quotations?size=1&page=1", a);
        assertThat(page2.body().path("total").asInt()).isEqualTo(2);
        assertThat(page2.body().path("items").size()).as("0-based paging, like every other list").isEqualTo(1);
        assertThat(get("/api/v1/quotations?size=1&page=2", a).body().path("items").size()).isZero();
        assertThat(get("/api/v1/quotations?status=APPROVED", a).body().path("total").asInt()).isZero();
        assertThat(reload(b, q.id()).status()).as("another seller cannot see it").isEqualTo(404);
        assertThat(get("/api/v1/quotations", b).body().path("total").asInt()).isZero();
        assertThat(reload(admin, q.id()).status()).as("quote.all sees everything").isEqualTo(200);
        assertThat(reload(other, q.id()).status()).as("another tenant cannot see it").isEqualTo(404);
        assertThat(post("/api/v1/quotations/" + q.id() + "/submit", other, Map.of("version", 1)).status()).isEqualTo(404);
        assertThat(delete("/api/v1/quotations/" + q.id(), other).status()).isEqualTo(404);
        // a quotation cannot be raised against somebody else's opportunity, even with a valid id
        UUID foreignOpp = opportunity(other);
        assertThat(quote(admin, foreignOpp, List.of(line("x", 1, 1, 0))).status()).isEqualTo(404);
        // Row-Level Security: with no tenant context the runtime role sees nothing
        Long visible = new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
            "jdbc:postgresql://localhost:5432/crm_test", "crm_app", "CrmApp@123")).queryForObject("SELECT count(*) FROM quotes.quotations", Long.class);
        assertThat(visible).isZero();
        // only drafts can be deleted
        assertThat(delete("/api/v1/quotations/" + q.id(), a).status()).as("seller lacks quote.delete").isEqualTo(403);
    }

    @Test
    void priceBooksSupplyPricesAndMustMatchTheQuotationCurrency() throws Exception {
        Session admin = register("Pricebook Org " + uniq());
        UUID opp = opportunity(admin);
        UUID prod = product(admin, "PB", "500.00", "0");
        Resp pb = post("/api/v1/price-books", admin, Map.of("name", "Partner " + uniq(), "currency", "INR"));
        assertThat(pb.status()).as(pb.body().toString()).isEqualTo(201);
        assertThat(post("/api/v1/price-book-entries", admin, Map.of("priceBookId", pb.id().toString(), "productId", prod.toString(), "unitPrice", "400.00")).status()).isEqualTo(201);
        Resp q = post("/api/v1/quotations", admin, Map.of("name", "With book", "opportunityId", opp.toString(), "priceBookId", pb.id().toString(),
            "lines", List.of(Map.of("productId", prod.toString(), "quantity", 2))));
        assertThat(q.status()).as(q.body().toString()).isEqualTo(201);
        assertThat(q.body().path("lines").get(0).path("unitPrice").decimalValue()).as("price book overrides list price").isEqualByComparingTo("400.00");
        Resp usd = post("/api/v1/quotations", admin, Map.of("name", "USD", "opportunityId", opp.toString(), "currency", "USD", "priceBookId", pb.id().toString()));
        assertThat(usd.status()).as("INR price book on a USD quotation").isEqualTo(422);
        Resp usdProduct = post("/api/v1/quotations", admin, Map.of("name", "USD2", "opportunityId", opp.toString(), "currency", "USD",
            "lines", List.of(Map.of("productId", prod.toString(), "quantity", 1))));
        assertThat(usdProduct.status()).as("INR list price cannot be silently used in USD").isEqualTo(422);
    }

    @Test
    void approvalOutcomesCreateFollowUpTasksExactlyOnce() throws Exception {
        Session admin = register("Tasks Org " + uniq());
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        Session mgr = addUser(admin, "Manager", "SALES_MANAGER");
        Resp q = quote(exec, opportunity(exec), List.of(line("Discounted", 1, 1000, 30)));
        submit(exec, q);
        post("/api/v1/quotations/" + q.id() + "/reject", mgr, Map.of("comment", "Too generous"));
        for (int i = 0; i < 40; i++) { owner.update("UPDATE integration.outbox_events SET next_attempt_at = now() WHERE status = 'PENDING'"); dispatcher.dispatchOnce(); }
        List<Map<String, Object>> tasks = owner.queryForList("SELECT subject, description, priority FROM sales.activities WHERE tenant_id = ? AND subject LIKE 'Revise quotation%'", admin.tenantId());
        assertThat(tasks).hasSize(1);
        assertThat(tasks.get(0).get("description").toString()).contains("Too generous");
        // the owner sees the task through the normal API
        assertThat(get("/api/v1/tasks?q=Revise", exec).body().path("total").asInt()).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM integration.outbox_events WHERE tenant_id = ? AND event_type = 'quotation.rejected'", Long.class, admin.tenantId())).isEqualTo(1);
    }

    @Test
    void roleCatalogueEntriesAreGrantedToNewTenantsAndCustomRolesNeedExplicitPermission() throws Exception {
        Session admin = register("Perm Org " + uniq());
        Session support = addUser(admin, "Agent", "SUPPORT_AGENT");
        assertThat(get("/api/v1/quotations", support).status()).as("support agents have no quotation access").isEqualTo(403);
        assertThat(get("/api/v1/products", support).status()).as("agents read the catalogue to tag tickets").isEqualTo(200);
        assertThat(post("/api/v1/products", support, Map.of("sku", "X", "name", "X", "unitPrice", 1)).status()).isEqualTo(403);
        Session exec = addUser(admin, "Seller", "SALES_EXEC");
        assertThat(get("/api/v1/products", exec).status()).isEqualTo(200);
        assertThat(post("/api/v1/products", exec, Map.of("sku", "X", "name", "X", "unitPrice", 1)).status()).as("sellers read the catalogue, they do not edit it").isEqualTo(403);
        assertThat(get("/api/v1/approvals/inbox", exec).status()).isEqualTo(403);
    }
}
