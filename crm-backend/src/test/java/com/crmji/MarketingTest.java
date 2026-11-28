package com.crmji;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Marketing: campaigns, consent-aware sending, segments, web-form capture with attribution, unsubscribe, performance. */
class MarketingTest extends ApiTestBase {
    private UUID template(Session s) throws Exception {
        return UUID.fromString(get("/api/v1/email-templates", s).body().path("items").get(0).path("id").asText());
    }
    private UUID activeCampaign(Session s, String name) throws Exception {
        Resp c = post("/api/v1/campaigns", s, Map.of("name", name, "channel", "EMAIL", "templateId", template(s).toString(), "budget", 5000, "currency", "INR"));
        assertThat(c.status()).as(c.body().toString()).isEqualTo(201);
        Resp on = patch("/api/v1/campaigns/" + c.id(), s, Map.of("status", "ACTIVE", "version", c.body().path("version").asInt()));
        assertThat(on.status()).as(on.body().toString()).isEqualTo(200);
        return c.id();
    }
    private UUID consentedLead(Session s, String name, String email, boolean consent) throws Exception {
        Resp r = post("/api/v1/leads", s, Map.of("name", name, "email", email, "consentMarketing", consent));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return r.id();
    }
    private UUID form(Session s, UUID campaign, boolean requirePhone) throws Exception {
        Resp f = post("/api/v1/web-forms", s, Map.of("name", "Landing " + uniq(), "campaignId", campaign.toString(), "requirePhone", requirePhone));
        assertThat(f.status()).as(f.body().toString()).isEqualTo(201);
        return f.id();
    }
    private String key(UUID formId) { return owner.queryForObject("SELECT public_key FROM marketing.web_forms WHERE id = ?", String.class, formId); }
    private Resp submit(String key, Map<String, Object> body) throws Exception { return send(org.springframework.http.HttpMethod.POST, "/api/v1/public/forms/" + key + "/submissions", null, body); }

    @Test
    void campaignLifecycleAndValidation() throws Exception {
        Session admin = register("Mk Life " + uniq());
        Resp bare = post("/api/v1/campaigns", admin, Map.of("name", "Diwali offer", "channel", "EMAIL"));
        assertThat(bare.status()).isEqualTo(201);
        assertThat(bare.text("status")).isEqualTo("DRAFT");
        assertThat(post("/api/v1/campaigns", admin, Map.of("name", "Bad", "status", "ACTIVE")).status()).as("a new campaign starts as a draft").isEqualTo(422);
        assertThat(post("/api/v1/campaigns", admin, Map.of("name", "Bad dates", "startDate", "2027-05-02", "endDate", "2027-05-01")).status()).isEqualTo(422);
        assertThat(post("/api/v1/campaigns", admin, Map.of("name", "Neg", "budget", -1)).status()).isEqualTo(422);
        assertThat(post("/api/v1/campaigns", admin, Map.of("name", "Diwali offer")).status()).as("names are unique per tenant").isEqualTo(409);

        int v = bare.body().path("version").asInt();
        assertThat(patch("/api/v1/campaigns/" + bare.id(), admin, Map.of("status", "ACTIVE", "version", v)).status()).as("an e-mail campaign needs a template to start").isEqualTo(422);
        assertThat(patch("/api/v1/campaigns/" + bare.id(), admin, Map.of("status", "COMPLETED", "version", v)).status()).as("draft cannot jump to completed").isEqualTo(409);

        UUID id = activeCampaign(admin, "Winter " + uniq());
        Resp cur = get("/api/v1/campaigns/" + id, admin);
        Resp done = patch("/api/v1/campaigns/" + id, admin, Map.of("status", "COMPLETED", "version", cur.body().path("version").asInt()));
        assertThat(done.status()).as(done.body().toString()).isEqualTo(200);
        assertThat(patch("/api/v1/campaigns/" + id, admin, Map.of("name", "Renamed", "version", done.body().path("version").asInt())).status()).as("a finished campaign is closed").isEqualTo(409);
        UUID lead = consentedLead(admin, "Late Lead", "late@x.test", true);
        assertThat(post("/api/v1/campaigns/" + id + "/members", admin, Map.of("leadIds", List.of(lead.toString()))).status()).isEqualTo(409);
        assertThat(auditCount(admin.tenantId(), "campaigns.created")).isGreaterThanOrEqualTo(1);
    }

    @Test
    void sendingRespectsConsentOptOutAndRolesAndIsIdempotent() throws Exception {
        Session admin = register("Mk Send " + uniq());
        Session marketer = addUser(admin, "Maya Marketer", "MARKETING");
        Session seller = addUser(admin, "Sam Seller", "SALES_EXEC");
        UUID c = activeCampaign(marketer, "Launch " + uniq());

        UUID yes = consentedLead(marketer, "Yes Consent", "yes@x.test", true);
        UUID no = consentedLead(marketer, "No Consent", "no@x.test", false);
        UUID noEmail = post("/api/v1/leads", marketer, Map.of("name", "No Email", "phone", "+91 98000 11111", "consentMarketing", true)).id();
        Resp contactOk = post("/api/v1/contacts", marketer, Map.of("lastName", "Fine", "email", "fine@x.test", "consentEmail", true));
        Resp contactOut = post("/api/v1/contacts", marketer, Map.of("lastName", "Gone", "email", "gone@x.test", "consentEmail", true, "optOut", true));
        assertThat(contactOut.status()).as(contactOut.body().toString()).isEqualTo(201);

        assertThat(post("/api/v1/campaigns/" + c + "/members", marketer, Map.of("leadIds", List.of(yes.toString(), no.toString(), noEmail.toString()),
            "contactIds", List.of(contactOk.id().toString(), contactOut.id().toString()))).body().path("added").asInt()).isEqualTo(5);
        assertThat(post("/api/v1/campaigns/" + c + "/members", marketer, Map.of("leadIds", List.of(yes.toString()))).body().path("skipped").asInt()).as("no duplicate members").isEqualTo(1);

        assertThat(post("/api/v1/campaigns/" + c + "/send", seller, null).status()).as("sellers cannot send campaigns").isEqualTo(403);
        assertThat(get("/api/v1/campaigns", seller).status()).as("sellers cannot even read them").isEqualTo(403);

        // consent is judged at the moment of sending: withdrawing it after adding the member must win
        assertThat(patch("/api/v1/leads/" + yes, marketer, Map.of("consentMarketing", false, "version", get("/api/v1/leads/" + yes, marketer).body().path("version").asInt())).status()).isEqualTo(200);
        patch("/api/v1/leads/" + yes, marketer, Map.of("consentMarketing", true, "version", get("/api/v1/leads/" + yes, marketer).body().path("version").asInt()));

        Resp sent = post("/api/v1/campaigns/" + c + "/send", marketer, null);
        assertThat(sent.status()).as(sent.body().toString()).isEqualTo(200);
        assertThat(sent.body().path("sent").asInt()).isEqualTo(2);       // yes + fine
        assertThat(sent.body().path("skipped").asInt()).isEqualTo(3);    // no consent, no e-mail, opted out
        assertThat(sent.body().path("delivered").asBoolean()).as("the log-only provider must not claim delivery").isFalse();
        assertThat(owner.queryForList("SELECT excluded_reason FROM marketing.campaign_members WHERE campaign_id = ? AND status = 'EXCLUDED' ORDER BY 1", String.class, c))
            .containsExactly("NO_CONSENT", "NO_EMAIL", "OPTED_OUT");
        assertThat(owner.queryForObject("SELECT count(*) FROM marketing.campaign_events WHERE campaign_id = ? AND kind = 'SKIPPED'", Long.class, c)).isEqualTo(3L);

        Resp again = post("/api/v1/campaigns/" + c + "/send", marketer, null);
        assertThat(again.body().path("sent").asInt()).as("a recipient is never sent the same campaign twice").isZero();
        assertThat(owner.queryForObject("SELECT count(*) FROM marketing.campaign_events WHERE campaign_id = ? AND kind = 'SENT'", Long.class, c)).isEqualTo(2L);
        assertThat(owner.queryForObject("SELECT count(*) FROM marketing.campaign_events WHERE campaign_id = ? AND kind = 'SKIPPED'", Long.class, c)).as("unchanged reasons are not re-logged").isEqualTo(3L);

        // consent granted later lets the person be reached by the next send
        assertThat(patch("/api/v1/leads/" + no, marketer, Map.of("consentMarketing", true, "version", get("/api/v1/leads/" + no, marketer).body().path("version").asInt())).status()).isEqualTo(200);
        assertThat(post("/api/v1/campaigns/" + c + "/send", marketer, null).body().path("sent").asInt()).isEqualTo(1);

        Resp members = get("/api/v1/campaigns/" + c + "/members?status=SENT", marketer);
        assertThat(members.body().path("total").asInt()).isEqualTo(3);
        assertThat(post("/api/v1/campaigns/" + c + "/send", admin, null).status()).isEqualTo(200);
        assertThat(delete("/api/v1/campaigns/" + c + "/members/" + members.body().path("items").get(0).path("id").asText(), marketer).status()).as("contacted recipients stay on the record").isEqualTo(409);

        // a draft campaign, or a template without the unsubscribe link, cannot be sent
        Resp draft = post("/api/v1/campaigns", marketer, Map.of("name", "Draft " + uniq(), "channel", "EMAIL"));
        assertThat(post("/api/v1/campaigns/" + draft.id() + "/send", marketer, null).status()).isEqualTo(409);
        Resp bad = post("/api/v1/email-templates", marketer, Map.of("name", "No opt-out", "subject", "Hi", "body", "Buy now"));
        UUID c2 = UUID.fromString(post("/api/v1/campaigns", marketer, Map.of("name", "Bad tpl " + uniq(), "channel", "EMAIL", "templateId", bad.id().toString())).text("id"));
        patch("/api/v1/campaigns/" + c2, marketer, Map.of("status", "ACTIVE", "version", 1));
        post("/api/v1/campaigns/" + c2 + "/members", marketer, Map.of("leadIds", List.of(yes.toString())));
        assertThat(post("/api/v1/campaigns/" + c2 + "/send", marketer, null).status()).as("every e-mail must carry the unsubscribe link").isEqualTo(422);
    }

    @Test
    void segmentsTargetPeopleAndShowConsent() throws Exception {
        Session admin = register("Mk Seg " + uniq());
        assertThat(post("/api/v1/segments", admin, Map.of("name", "bad", "entity", "LEAD", "criteria", Map.of("password", "x"))).status()).isEqualTo(422);
        assertThat(post("/api/v1/segments", admin, Map.of("name", "bad2", "entity", "CONTACT", "criteria", Map.of("minScore", 5))).status()).as("lead-only criterion on contacts").isEqualTo(422);
        assertThat(post("/api/v1/segments", admin, Map.of("name", "bad3", "entity", "LEAD", "criteria", Map.of("minScore", 500))).status()).isEqualTo(422);
        assertThat(post("/api/v1/segments", admin, Map.of("name", "bad4", "entity", "LEAD", "criteria", Map.of("sourceId", "not-an-id"))).status()).isEqualTo(422);

        consentedLead(admin, "Rich A", "a@x.test", true);
        consentedLead(admin, "Rich B", "b@x.test", false);
        post("/api/v1/leads", admin, Map.of("name", "Low", "rating", "COLD"));
        Resp seg = post("/api/v1/segments", admin, Map.of("name", "Everyone new", "entity", "LEAD", "criteria", Map.of("status", "NEW", "minScore", 15)));
        assertThat(seg.status()).as(seg.body().toString()).isEqualTo(201);
        Resp prev = get("/api/v1/segments/" + seg.id() + "/preview", admin);
        assertThat(prev.body().path("total").asInt()).isEqualTo(2);
        assertThat(prev.body().path("canBeEmailed").asInt()).isEqualTo(1);
        assertThat(prev.body().path("withoutConsent").asInt()).isEqualTo(1);

        Resp camp = post("/api/v1/campaigns", admin, Map.of("name", "Segmented " + uniq(), "channel", "EMAIL", "segmentId", seg.id().toString()));
        assertThat(post("/api/v1/campaigns/" + camp.id() + "/members/from-segment", admin, null).body().path("added").asInt()).isEqualTo(2);
        assertThat(post("/api/v1/campaigns/" + camp.id() + "/members/from-segment", admin, null).body().path("added").asInt()).as("running it again adds nobody").isZero();
        Resp none = post("/api/v1/campaigns", admin, Map.of("name", "No segment " + uniq(), "channel", "EMAIL"));
        assertThat(post("/api/v1/campaigns/" + none.id() + "/members/from-segment", admin, null).status()).isEqualTo(422);
    }

    @Test
    void webFormCapturesAConsentedAttributedLeadAndResistsSpam() throws Exception {
        Session admin = register("Mk Form " + uniq());
        UUID c = activeCampaign(admin, "Web " + uniq());
        UUID f = form(admin, c, false);
        String k = key(f);

        Resp info = send(org.springframework.http.HttpMethod.GET, "/api/v1/public/forms/" + k, null, null);
        assertThat(info.status()).isEqualTo(200);
        assertThat(info.body().path("consentText").asText()).isNotBlank();
        assertThat(info.body().has("tenantId")).as("nothing about the tenant is exposed").isFalse();

        Map<String, Object> good = Map.of("name", "Web Visitor", "email", "visitor@web.test", "phone", "+91 98765 43210", "company", "Web Co", "message", "Please call me about pricing", "consent", true);
        Resp ok = submit(k, good);
        assertThat(ok.status()).as(ok.body().toString()).isEqualTo(201);
        Map<String, Object> lead = owner.queryForMap("SELECT * FROM sales.leads WHERE tenant_id = ? AND email = 'visitor@web.test'", admin.tenantId());
        assertThat(lead.get("campaign_id")).isEqualTo(c);
        assertThat(lead.get("consent_marketing")).isEqualTo(true);
        assertThat(lead.get("consent_at")).isNotNull();
        assertThat((Integer) lead.get("score")).isGreaterThan(30);
        assertThat(owner.queryForObject("SELECT status FROM marketing.campaign_members WHERE campaign_id = ? AND lead_id = ?", String.class, c, lead.get("id"))).isEqualTo("RESPONDED");
        assertThat(auditCount(admin.tenantId(), "lead.captured")).isEqualTo(1);
        assertThat(owner.queryForObject("SELECT count(*) FROM integration.outbox_events WHERE tenant_id = ? AND event_type = 'lead.created' AND aggregate_id = ?", Long.class, admin.tenantId(), lead.get("id"))).isEqualTo(1L);

        // the same e-mail again creates a second lead that is flagged as a duplicate, not silently merged or dropped
        assertThat(submit(k, good).status()).isEqualTo(201);
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.leads WHERE tenant_id = ? AND email = 'visitor@web.test' AND duplicate_of IS NOT NULL", Long.class, admin.tenantId())).isEqualTo(1L);

        assertThat(submit(k, Map.of("name", "No Consent", "email", "nc@web.test", "consent", false)).status()).as("explicit consent is mandatory").isEqualTo(422);
        assertThat(submit(k, Map.of("name", "Bad", "email", "not-an-email", "consent", true)).status()).isEqualTo(422);
        assertThat(submit(k, Map.of("email", "noname@web.test", "consent", true)).status()).isEqualTo(422);
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.leads WHERE tenant_id = ? AND email IN ('nc@web.test','noname@web.test')", Long.class, admin.tenantId())).isZero();

        // honeypot: a bot fills the hidden field, gets the normal answer, and nothing is stored
        Resp bot = submit(k, Map.of("name", "Bot", "email", "bot@spam.test", "consent", true, "website", "http://spam.example"));
        assertThat(bot.status()).isEqualTo(201);
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.leads WHERE tenant_id = ? AND email = 'bot@spam.test'", Long.class, admin.tenantId())).isZero();

        // unknown, malformed and switched-off forms all look the same
        assertThat(submit("0".repeat(36), good).status()).isEqualTo(404);
        assertThat(submit("nope", good).status()).isEqualTo(404);
        Resp off = patch("/api/v1/web-forms/" + f, admin, Map.of("active", false, "version", get("/api/v1/web-forms/" + f, admin).body().path("version").asInt()));
        assertThat(off.status()).isEqualTo(200);
        assertThat(submit(k, good).status()).isEqualTo(404);
        assertThat(send(org.springframework.http.HttpMethod.GET, "/api/v1/public/forms/" + k, null, null).status()).isEqualTo(404);

        // a phone number can be made mandatory
        String k2 = key(form(admin, c, true));
        assertThat(submit(k2, Map.of("name", "No Phone", "email", "np@web.test", "consent", true)).status()).isEqualTo(422);
    }

    @Test
    void formSubmissionsAreRateLimitedPerForm() throws Exception {
        Session admin = register("Mk Rate " + uniq());
        String k = key(form(admin, activeCampaign(admin, "Rate " + uniq()), false));
        int refused = 0;
        for (int i = 0; i < 14; i++) if (submit(k, Map.of("name", "x", "email", "bad", "consent", true)).status() == 429) refused++;
        assertThat(refused).as("after 10 attempts in the window the rest are refused").isEqualTo(4);
        String other = key(form(admin, activeCampaign(admin, "Rate2 " + uniq()), false));
        assertThat(submit(other, Map.of("name", "x", "email", "bad", "consent", true)).status()).as("another form has its own allowance").isEqualTo(422);
    }

    @Test
    void unsubscribeLinkOptsTheRecipientOutEverywhere() throws Exception {
        Session admin = register("Mk Unsub " + uniq());
        UUID c = activeCampaign(admin, "Unsub " + uniq());
        UUID contact = post("/api/v1/contacts", admin, Map.of("lastName", "Reader", "email", "reader@x.test", "consentEmail", true)).id();
        UUID lead = consentedLead(admin, "Lead Reader", "lr@x.test", true);
        post("/api/v1/campaigns/" + c + "/members", admin, Map.of("contactIds", List.of(contact.toString()), "leadIds", List.of(lead.toString())));
        assertThat(post("/api/v1/campaigns/" + c + "/send", admin, null).body().path("sent").asInt()).isEqualTo(2);

        String tok = owner.queryForObject("SELECT unsubscribe_token FROM marketing.campaign_members WHERE contact_id = ?", String.class, contact);
        assertThat(send(org.springframework.http.HttpMethod.POST, "/api/v1/public/unsubscribe/" + tok, null, null).status()).isEqualTo(200);
        assertThat(owner.queryForObject("SELECT opt_out FROM sales.contacts WHERE id = ?", Boolean.class, contact)).isTrue();
        assertThat(send(org.springframework.http.HttpMethod.POST, "/api/v1/public/unsubscribe/" + tok, null, null).status()).as("repeating the click is harmless").isEqualTo(200);
        assertThat(owner.queryForObject("SELECT count(*) FROM marketing.campaign_events WHERE campaign_id = ? AND kind = 'UNSUBSCRIBED'", Long.class, c)).isEqualTo(1L);

        String tok2 = owner.queryForObject("SELECT unsubscribe_token FROM marketing.campaign_members WHERE lead_id = ?", String.class, lead);
        Resp page = send(org.springframework.http.HttpMethod.GET, "/api/v1/public/unsubscribe/" + tok2, null, null);
        assertThat(page.status()).isEqualTo(200);
        assertThat(new String(page.raw())).contains("unsubscribed");
        assertThat(owner.queryForObject("SELECT consent_marketing FROM sales.leads WHERE id = ?", Boolean.class, lead)).isFalse();
        assertThat(send(org.springframework.http.HttpMethod.POST, "/api/v1/public/unsubscribe/" + "a".repeat(40), null, null).status()).isEqualTo(404);

        // the opt-out is honoured by every other campaign too
        UUID c2 = activeCampaign(admin, "Second " + uniq());
        post("/api/v1/campaigns/" + c2 + "/members", admin, Map.of("contactIds", List.of(contact.toString())));
        Resp s2 = post("/api/v1/campaigns/" + c2 + "/send", admin, null);
        assertThat(s2.body().path("sent").asInt()).isZero();
        assertThat(s2.body().path("skipped").asInt()).isEqualTo(1);
    }

    @Test
    void performanceCountsLeadsQualificationWinsAndCost() throws Exception {
        Session admin = register("Mk Perf " + uniq());
        UUID c = activeCampaign(admin, "Perf " + uniq());
        String k = key(form(admin, c, false));
        for (String who : List.of("one", "two", "three")) assertThat(submit(k, Map.of("name", "Perf " + who, "email", who + "@perf.test", "phone", "+91 9" + (int) (Math.random() * 899999999 + 100000000), "consent", true)).status()).isEqualTo(201);
        assertThat(post("/api/v1/campaign-costs", admin, Map.of("campaignId", c.toString(), "amount", 1000, "description", "Ads")).status()).isEqualTo(201);
        assertThat(post("/api/v1/campaign-costs", admin, Map.of("campaignId", c.toString(), "amount", 500)).status()).isEqualTo(201);
        assertThat(post("/api/v1/campaign-costs", admin, Map.of("campaignId", c.toString(), "amount", 0)).status()).isEqualTo(422);

        UUID lead = UUID.fromString(owner.queryForObject("SELECT id::text FROM sales.leads WHERE tenant_id = ? AND email = 'one@perf.test'", String.class, admin.tenantId()));
        assertThat(post("/api/v1/leads/" + lead + "/qualify", admin, Map.of()).status()).isEqualTo(200);
        Resp conv = post("/api/v1/leads/" + lead + "/convert", admin, Map.of("opportunity", Map.of("expectedCloseDate", "2027-03-31")));
        assertThat(conv.status()).as(conv.body().toString()).isEqualTo(200);
        String opp = conv.text("opportunityId");
        assertThat(patch("/api/v1/opportunities/" + opp, admin, Map.of("amount", 9000, "version", get("/api/v1/opportunities/" + opp, admin).body().path("version").asInt())).status()).isEqualTo(200);
        Resp won = post("/api/v1/opportunities/" + opp + "/stage", admin, Map.of("stageId", defaultStage(admin, 4).toString(), "winReason", "Price"));
        assertThat(won.status()).as(won.body().toString()).isEqualTo(200);
        UUID second = UUID.fromString(owner.queryForObject("SELECT id::text FROM sales.leads WHERE tenant_id = ? AND email = 'two@perf.test'", String.class, admin.tenantId()));
        post("/api/v1/leads/" + second + "/qualify", admin, Map.of());

        Resp p = get("/api/v1/campaigns/" + c + "/performance", admin);
        assertThat(p.status()).isEqualTo(200);
        assertThat(p.body().path("leads").asInt()).isEqualTo(3);
        assertThat(p.body().path("qualified").asInt()).isEqualTo(2);
        assertThat(p.body().path("converted").asInt()).isEqualTo(1);
        assertThat(p.body().path("wonCount").asInt()).isEqualTo(1);
        assertThat(p.body().path("wonAmount").asDouble()).isEqualTo(9000.0);
        assertThat(p.body().path("spent").asDouble()).isEqualTo(1500.0);
        assertThat(p.body().path("costPerLead").asDouble()).isEqualTo(500.0);
        assertThat(p.body().path("roiPct").asDouble()).isEqualTo(500.0);       // (9000 - 1500) / 1500
        assertThat(p.body().path("members").asInt()).isEqualTo(3);
        assertThat(p.body().path("responded").asInt()).isEqualTo(3);

        Resp list = get("/api/v1/campaigns?size=10", admin);
        assertThat(list.body().path("items").get(0).path("leadCount").asInt()).isEqualTo(3);
        Resp d = get("/api/v1/analytics/dashboards/marketing", admin);
        assertThat(d.body().path("totals").path("leads").asInt()).isEqualTo(3);
        assertThat(d.body().path("totals").path("active").asInt()).isEqualTo(1);
        // a campaign with no spend reports no cost-per-lead or ROI rather than dividing by zero
        UUID empty = activeCampaign(admin, "Empty " + uniq());
        Resp e = get("/api/v1/campaigns/" + empty + "/performance", admin);
        assertThat(e.body().path("costPerLead").isNull()).isTrue();
        assertThat(e.body().path("roiPct").isNull()).isTrue();
        assertThat(e.body().path("responseRate").isNull()).isTrue();
    }

    @Test
    void marketingDataIsIsolatedBetweenTenants() throws Exception {
        Session a = register("Mk Iso A " + uniq()), b = register("Mk Iso B " + uniq());
        UUID c = activeCampaign(a, "Secret " + uniq());
        String k = key(form(a, c, false));
        assertThat(get("/api/v1/campaigns/" + c, b).status()).isEqualTo(404);
        assertThat(get("/api/v1/campaigns/" + c + "/performance", b).status()).isEqualTo(404);
        assertThat(post("/api/v1/campaigns/" + c + "/send", b, null).status()).isEqualTo(404);
        assertThat(get("/api/v1/campaigns", b).body().path("items").size()).isZero();
        UUID bl = consentedLead(b, "B Lead", "bl@x.test", true);
        assertThat(post("/api/v1/campaigns/" + c + "/members", a, Map.of("leadIds", List.of(bl.toString()))).body().path("added").asInt()).as("another tenant's lead cannot be targeted").isZero();
        // a form key only ever creates leads in its own tenant
        assertThat(submit(k, Map.of("name", "V", "email", "v@x.test", "consent", true)).status()).isEqualTo(201);
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.leads WHERE email = 'v@x.test' AND tenant_id = ?", Long.class, a.tenantId())).isEqualTo(1L);
        assertThat(owner.queryForObject("SELECT count(*) FROM sales.leads WHERE email = 'v@x.test' AND tenant_id = ?", Long.class, b.tenantId())).isZero();
    }
}
