package com.crmji;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Customer portal: separate identity, strict account scoping, self-service ticket / quotation / contract flows. */
class PortalTest extends ApiTestBase {
    private Resp ok(Resp r) { assertThat(r.status()).as(r.body().toString()).isBetween(200, 201); return r; }

    private UUID contact(Session s, UUID account, String email) throws Exception {
        return ok(post("/api/v1/contacts", s, Map.of("firstName", "Cora", "lastName", "Customer " + uniq(), "email", email, "accountId", account.toString()))).id();
    }
    private UUID sentQuotation(Session s, UUID account) throws Exception {
        UUID opp = ok(post("/api/v1/opportunities", s, Map.of("name", "Deal " + uniq(), "accountId", account.toString(), "amount", 1000))).id();
        Resp q = ok(post("/api/v1/quotations", s, Map.of("name", "Proposal " + uniq(), "opportunityId", opp.toString(),
            "lines", List.of(Map.of("description", "Setup", "quantity", 2, "unitPrice", 500, "discountPct", 0, "taxRate", 18)))));
        owner.update("UPDATE quotes.quotations SET status = 'SENT', sent_at = now() WHERE id = ?::uuid", q.id().toString());
        return q.id();
    }
    private Session portalUser(Session admin, UUID contactId) throws Exception {
        Resp inv = ok(post("/api/v1/portal-users/invite", admin, Map.of("contactId", contactId.toString())));
        Resp acc = ok(post("/api/v1/auth/accept-invite", null, Map.of("token", inv.text("inviteToken"), "password", PW)));
        return new Session(acc.text("accessToken"), acc.text("refreshToken"), admin.tenantId(), UUID.fromString(inv.text("id")), inv.text("email"));
    }

    @Test
    void customersSeeOnlyTheirOwnCompanyAndCannotUseTheCrm() throws Exception {
        Session admin = register("Portal " + uniq());
        UUID accA = account(admin, "Acme " + uniq()), accB = account(admin, "Other " + uniq());
        UUID cA = contact(admin, accA, "cora" + uniq() + "@acme.example"), cB = contact(admin, accB, "bob" + uniq() + "@other.example");
        assertThat(post("/api/v1/portal-users/invite", admin, Map.of("contactId", cA.toString())).status()).isEqualTo(201);
        assertThat(post("/api/v1/portal-users/invite", admin, Map.of("contactId", cA.toString())).status()).as("one portal account per contact").isEqualTo(409);
        // the invited-but-not-accepted user cannot do anything; a second tenant user is unaffected
        UUID noEmail = ok(post("/api/v1/contacts", admin, Map.of("lastName", "Mute", "accountId", accA.toString()))).id();
        assertThat(post("/api/v1/portal-users/invite", admin, Map.of("contactId", noEmail.toString())).status()).as("no e-mail").isEqualTo(422);

        Session rep = addUser(admin, "Rita Rep", "SALES_EXEC");
        assertThat(post("/api/v1/portal-users/invite", rep, Map.of("contactId", cB.toString())).status()).as("sales exec has no portal.manage").isEqualTo(403);

        Resp inv = ok(get("/api/v1/portal-users", admin));
        assertThat(inv.body()).hasSize(1);
        // the first invitation stays pending; the second company's contact accepts
        Session pa = portalUser(admin, cB);
        UUID ticketB = ok(post("/api/v1/tickets", admin, Map.of("subject", "B ticket", "accountId", accB.toString(), "requesterName", "Bob"))).id();
        UUID ticketA = ok(post("/api/v1/tickets", admin, Map.of("subject", "A ticket", "accountId", accA.toString(), "requesterName", "Cora"))).id();

        // B's portal user: own company only
        assertThat(get("/api/v1/portal/me", pa).body().path("account").path("id").asText()).isEqualTo(accB.toString());
        Resp list = get("/api/v1/portal/tickets", pa);
        assertThat(list.body()).hasSize(1);
        assertThat(list.body().get(0).path("subject").asText()).isEqualTo("B ticket");
        assertThat(get("/api/v1/portal/tickets/" + ticketA, pa).status()).as("another company's ticket").isEqualTo(404);
        assertThat(post("/api/v1/portal/tickets/" + ticketA + "/comments", pa, Map.of("body", "hi")).status()).isEqualTo(404);

        // the portal identity has no way into the CRM
        for (String path : List.of("/api/v1/leads", "/api/v1/accounts", "/api/v1/tickets", "/api/v1/users", "/api/v1/integration/api-keys", "/api/v1/dashboard/summary"))
            assertThat(get(path, pa).status()).as(path).isEqualTo(403);
        assertThat(get("/api/v1/portal/me", admin).status()).as("staff cannot use the customer area").isEqualTo(403);
        assertThat(get("/api/v1/portal/tickets", rep).status()).isEqualTo(403);

        // ticket round trip
        Resp t = ok(post("/api/v1/portal/tickets", pa, Map.of("subject", "Printer on fire", "description", "Smoke", "priority", "HIGH")));
        UUID tid = t.id();
        assertThat(t.text("status")).isEqualTo("NEW");
        assertThat(post("/api/v1/portal/tickets", pa, Map.of("subject", "x", "priority", "URGENT")).status()).as("customers cannot self-declare urgent").isEqualTo(422);
        assertThat(owner.queryForObject("SELECT channel || ':' || (response_due_at IS NOT NULL) FROM support.tickets WHERE id = ?::uuid", String.class, tid.toString())).isEqualTo("PORTAL:true");
        assertThat(post("/api/v1/tickets/" + tid + "/comments", admin, Map.of("body", "INTERNAL: customer is shouting", "internal", true)).status()).isEqualTo(200);
        assertThat(post("/api/v1/tickets/" + tid + "/comments", admin, Map.of("body", "We are on it")).status()).isEqualTo(200);
        Resp view = get("/api/v1/portal/tickets/" + tid, pa);
        assertThat(view.body().path("comments")).hasSize(1);
        assertThat(view.body().path("comments").get(0).path("author").asText()).isEqualTo("Support");
        assertThat(view.body().toString()).doesNotContain("INTERNAL").doesNotContain("assignee").doesNotContain("ownerId");
        Resp rep2 = ok(post("/api/v1/portal/tickets/" + tid + "/comments", pa, Map.of("body", "Thanks")));
        assertThat(rep2.body().path("comments")).hasSize(2);
        assertThat(post("/api/v1/portal/tickets/" + tid + "/feedback", pa, Map.of("rating", 5)).status()).as("not resolved yet").isEqualTo(409);
        owner.update("UPDATE support.tickets SET status = 'RESOLVED', resolved_at = now() WHERE id = ?::uuid", tid.toString());
        assertThat(post("/api/v1/portal/tickets/" + tid + "/feedback", pa, Map.of("rating", 9)).status()).isEqualTo(422);
        assertThat(post("/api/v1/portal/tickets/" + tid + "/feedback", pa, Map.of("rating", 4, "comment", "Quick")).status()).isEqualTo(200);
        assertThat(post("/api/v1/portal/tickets/" + tid + "/feedback", pa, Map.of("rating", 1)).status()).as("only once").isEqualTo(409);
        assertThat(post("/api/v1/portal/tickets/" + tid + "/comments", pa, Map.of("body", "It broke again")).status()).isEqualTo(200);
        assertThat(owner.queryForObject("SELECT status FROM support.tickets WHERE id = ?::uuid", String.class, tid.toString())).as("a customer reply reopens the ticket").isEqualTo("OPEN");

        // deactivation cuts access at once
        assertThat(post("/api/v1/portal-users/" + pa.userId() + "/deactivate", admin, Map.of()).status()).isEqualTo(200);
        assertThat(get("/api/v1/portal/me", pa).status()).isEqualTo(403);
        assertThat(post("/api/v1/auth/refresh", null, Map.of("refreshToken", pa.refresh())).status()).isEqualTo(401);
        assertThat(auditCount(admin.tenantId(), "portal_user.deactivated")).isEqualTo(1);
    }

    @Test
    void customersAcceptQuotationsAndSignContractsWithEvidence() throws Exception {
        Session admin = register("PortalDeals " + uniq());
        UUID acc = account(admin, "Buyer " + uniq()), other = account(admin, "Rival " + uniq());
        Session pa = portalUser(admin, contact(admin, acc, "buyer" + uniq() + "@x.example"));
        UUID q = sentQuotation(admin, acc), qOther = sentQuotation(admin, other);
        UUID draft = ok(post("/api/v1/quotations", admin, Map.of("name", "Hidden draft", "opportunityId",
            ok(post("/api/v1/opportunities", admin, Map.of("name", "D", "accountId", acc.toString(), "amount", 1))).id().toString()))).id();

        Resp list = get("/api/v1/portal/quotations", pa);
        assertThat(list.body()).hasSize(1);
        assertThat(get("/api/v1/portal/quotations/" + qOther, pa).status()).isEqualTo(404);
        assertThat(get("/api/v1/portal/quotations/" + draft, pa).status()).as("drafts are not visible").isEqualTo(404);
        Resp detail = get("/api/v1/portal/quotations/" + q, pa);
        assertThat(detail.body().path("lines")).hasSize(1);
        assertThat(detail.body().path("total").decimalValue()).isEqualByComparingTo("1180.00");
        byte[] pdf = get("/api/v1/portal/quotations/" + q + "/pdf", pa).raw();
        assertThat(new String(pdf, 0, 5)).isEqualTo("%PDF-");

        assertThat(post("/api/v1/portal/quotations/" + q + "/accept", pa, Map.of("signedBy", "Cora Customer")).status()).as("must confirm agreement").isEqualTo(422);
        assertThat(post("/api/v1/portal/quotations/" + q + "/accept", pa, Map.of("signedBy", "Cora Customer", "agree", true, "signatureImage", "data:image/png;base64,AAAA")).status())
            .as("a fake image is refused").isEqualTo(422);
        Resp acc1 = post("/api/v1/portal/quotations/" + q + "/accept", pa, Map.of("signedBy", "Cora Customer", "agree", true));
        assertThat(acc1.status()).as(acc1.body().toString()).isEqualTo(200);
        assertThat(acc1.text("status")).isEqualTo("ACCEPTED");
        assertThat(post("/api/v1/portal/quotations/" + q + "/decline", pa, Map.of("signedBy", "late")).status()).as("already decided").isEqualTo(409);
        assertThat(owner.queryForObject("SELECT count(*) FROM documents.signatures WHERE entity_id = ?::uuid AND signer_kind = 'CUSTOMER'", Integer.class, q.toString())).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM comm.notifications WHERE entity_id = ?::uuid AND kind = 'quotation.accepted'", Integer.class, q.toString())).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM integration.outbox_events WHERE aggregate_id = ?::uuid AND event_type = 'quotation.accepted'", Integer.class, q.toString())).isEqualTo(1);

        // contract: staff drive it to APPROVED, the customer signs
        Resp c = ok(post("/api/v1/contracts", admin, Map.of("title", "Support 2026", "accountId", acc.toString(), "value", 50000, "startDate", "2026-01-01", "endDate", "2026-12-31", "terms", "Original terms")));
        UUID cid = c.id();
        assertThat(get("/api/v1/portal/contracts", pa).body()).as("drafts are not listed").isEmpty();
        ok(post("/api/v1/contracts/" + cid + "/submit", admin, Map.of()));
        ok(post("/api/v1/contracts/" + cid + "/approve", admin, Map.of()));
        assertThat(get("/api/v1/portal/contracts", pa).body()).hasSize(1);
        assertThat(post("/api/v1/portal/contracts/" + cid + "/sign", pa, Map.of("signedBy", "C", "agree", true)).status()).as("name too short").isEqualTo(422);
        Resp signed = post("/api/v1/portal/contracts/" + cid + "/sign", pa, Map.of("signedBy", "Cora Customer", "agree", true));
        assertThat(signed.status()).as(signed.body().toString()).isEqualTo(200);
        assertThat(signed.text("status")).isEqualTo("SIGNED");
        assertThat(signed.body().path("signatures").get(0).path("matchesCurrentDocument").asBoolean()).isTrue();
        assertThat(post("/api/v1/portal/contracts/" + cid + "/sign", pa, Map.of("signedBy", "Cora Customer", "agree", true)).status()).as("only once").isEqualTo(409);
        assertThat(new String(get("/api/v1/portal/contracts/" + cid + "/pdf", pa).raw(), 0, 5)).isEqualTo("%PDF-");
        // tampering after signature is detected by staff and customer alike
        owner.update("UPDATE sales.contracts SET terms = 'Quietly changed terms' WHERE id = ?::uuid", cid.toString());
        assertThat(get("/api/v1/contracts/" + cid + "/signatures", admin).body().path("signatures").get(0).path("matchesCurrentDocument").asBoolean()).isFalse();
        assertThat(get("/api/v1/portal/contracts/" + cid, pa).body().path("signatures").get(0).path("matchesCurrentDocument").asBoolean()).isFalse();
    }
}
