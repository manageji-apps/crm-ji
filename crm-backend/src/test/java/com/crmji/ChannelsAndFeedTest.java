package com.crmji;

import com.crmji.comm.ChannelGateway;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import static org.assertj.core.api.Assertions.assertThat;

/** SMS / WhatsApp / e-mail records and opt-outs, the calendar subscription link, PDFs and e-signature evidence. */
class ChannelsAndFeedTest extends ApiTestBase {
    private static final String PNG = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGP4z8DwHwAFAAH/q842iQAAAABJRU5ErkJggg==";
    private Resp ok(Resp r) { assertThat(r.status()).as(r.body().toString()).isBetween(200, 201); return r; }

    @Test
    void messagesAreRecordedOptOutsAreHonouredAndInboundRepliesAreMatched() throws Exception {
        Session admin = register("Chan " + uniq());
        Session mkt = addUser(admin, "Mia Marketing", "MARKETING");
        UUID acc = account(admin, "Reach " + uniq());
        UUID contact = ok(post("/api/v1/contacts", admin, Map.of("firstName", "Sam", "lastName", "Reach", "email", "sam" + uniq() + "@x.example", "mobile", "+91 98765 43210", "accountId", acc.toString()))).id();
        assertThat(get("/api/v1/channels/config", admin).body().path("smsWhatsappDelivers").asBoolean()).isFalse();

        Resp sent = ok(post("/api/v1/channels/send", admin, Map.of("channel", "SMS", "contactId", contact.toString(), "body", "Your demo is at 4pm", "entityType", "contact", "entityId", contact.toString())));
        assertThat(sent.text("status")).as("no gateway is configured, so nothing left the building").isEqualTo("LOGGED");
        assertThat(sent.body().path("delivered").asBoolean()).isFalse();
        assertThat(sent.text("address")).isEqualTo("+919876543210");
        assertThat(post("/api/v1/channels/send", admin, Map.of("channel", "SMS", "to", "12", "body", "x")).status()).isEqualTo(422);
        assertThat(post("/api/v1/channels/send", admin, Map.of("channel", "SMS", "to", "+919876543211", "body", " ")).status()).isEqualTo(422);
        assertThat(post("/api/v1/channels/send", admin, Map.of("channel", "EMAIL", "to", "a@b.example", "body", "no subject")).status()).isEqualTo(422);
        assertThat(post("/api/v1/channels/send", admin, Map.of("channel", "FAX", "to", "+919876543211", "body", "x")).status()).isEqualTo(422);
        assertThat(post("/api/v1/channels/send", mkt, Map.of("channel", "SMS", "to", "+919876543211", "body", "x")).status()).as("marketing role has no channel.send").isEqualTo(403);
        assertThat(ok(post("/api/v1/channels/send", admin, Map.of("channel", "EMAIL", "to", "Sam@X.example", "subject", "Hello", "body", "Hi Sam"))).text("address")).isEqualTo("sam@x.example");

        // a provider webhook, authenticated with an API key, delivers replies
        Resp key = ok(post("/api/v1/integration/api-keys", admin, Map.of("name", "SMS webhook", "permissions", List.of("channel.send"))));
        Resp reply = exec(MockMvcRequestBuilders.post("/api/v1/channels/inbound").header("X-API-Key", key.text("key")).contentType("application/json")
            .content("{\"channel\":\"SMS\",\"from\":\"919876543210\",\"body\":\"Can we move it?\"}"));
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(201);
        assertThat(reply.body().path("matchedContact").asBoolean()).isTrue();
        Resp stop = exec(MockMvcRequestBuilders.post("/api/v1/channels/inbound").header("X-API-Key", key.text("key")).contentType("application/json")
            .content("{\"channel\":\"SMS\",\"from\":\"+919876543210\",\"body\":\" stop \"}"));
        assertThat(stop.body().path("optedOut").asBoolean()).isTrue();
        Resp blocked = post("/api/v1/channels/send", admin, Map.of("channel", "SMS", "contactId", contact.toString(), "body", "More news"));
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(blocked.text("code")).isEqualTo("ADDRESS_OPTED_OUT");
        assertThat(get("/api/v1/channels/messages?contactId=" + contact, admin).body()).as("1 sent sms + 2 inbound + 1 e-mail has no contact link").hasSize(3);
        assertThat(get("/api/v1/channels/messages?contactId=" + contact, mkt).status()).isEqualTo(403);
        // a contact flagged opt-out is never messaged on any channel
        owner.update("UPDATE sales.contacts SET opt_out = true WHERE id = ?::uuid", contact.toString());
        assertThat(post("/api/v1/channels/send", admin, Map.of("channel", "EMAIL", "contactId", contact.toString(), "subject", "s", "body", "b")).text("code")).isEqualTo("CONTACT_OPTED_OUT");
        assertThat(auditCount(admin.tenantId(), "channel.opt_out")).isEqualTo(1);
    }

    @Test
    void httpGatewayReceivesTheMessageWithItsToken() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>(), auth = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/send", ex -> {
            seen.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)); auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] out = "{\"id\":\"SM123\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length); ex.getResponseBody().write(out); ex.close();
        });
        srv.createContext("/down", ex -> { ex.sendResponseHeaders(503, -1); ex.close(); });
        srv.start();
        try {
            String base = "http://127.0.0.1:" + srv.getAddress().getPort();
            ChannelGateway.Result r = new ChannelGateway("http", base + "/send", "secret-token").send("SMS", "+919876543210", "Hello");
            assertThat(r.delivered()).isTrue();
            assertThat(r.reference()).isEqualTo("SM123");
            assertThat(auth.get()).isEqualTo("Bearer secret-token");
            assertThat(seen.get()).contains("\"channel\":\"SMS\"").contains("+919876543210").contains("Hello");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ChannelGateway("http", base + "/down", "t").send("SMS", "+919876543210", "x")).hasMessageContaining("503");
        } finally { srv.stop(0); }
    }

    @Test
    void calendarSubscriptionLinkIsPrivateReplaceableAndSafelyEscaped() throws Exception {
        Session admin = register("Feed " + uniq());
        OffsetDateTime start = OffsetDateTime.now(ZoneOffset.UTC).plusDays(2).withNano(0);
        ok(post("/api/v1/calendar-events", admin, Map.of("title", "Board; review, Q4\nATTENDEE:mailto:evil@x.example", "startsAt", start.toString(), "endsAt", start.plusHours(1).toString(),
            "location", "Room 1", "meetingUrl", "https://meet.example/abc")));
        assertThat(get("/api/v1/calendar/feed", admin).body().path("exists").asBoolean()).isFalse();
        String path = ok(post("/api/v1/calendar/feed", admin, Map.of())).text("path");
        Resp feed = get(path, null);
        assertThat(feed.status()).isEqualTo(200);
        String ics = new String(feed.raw(), StandardCharsets.UTF_8);
        assertThat(ics).startsWith("BEGIN:VCALENDAR").contains("BEGIN:VEVENT").contains("SUMMARY:Board\\; review\\, Q4\\nATTENDEE:mailto:evil@x.example").contains("LOCATION:Room 1").endsWith("END:VCALENDAR\r\n");
        assertThat(ics.lines().filter(l -> l.startsWith("ATTENDEE"))).as("text cannot add calendar properties").isEmpty();
        assertThat(ics.lines().allMatch(l -> l.getBytes(StandardCharsets.UTF_8).length <= 75)).as("long lines are folded").isTrue();
        assertThat(get("/api/v1/public/calendar/not-a-real-token.ics", null).status()).isEqualTo(404);
        String again = ok(post("/api/v1/calendar/feed", admin, Map.of())).text("path");
        assertThat(get(path, null).status()).as("regenerating kills the old link").isEqualTo(404);
        assertThat(get(again, null).status()).isEqualTo(200);
    }

    @Test
    void pdfsAndStaffSignaturesCarryEvidence() throws Exception {
        Session admin = register("Sign " + uniq());
        UUID acc = account(admin, "Signer " + uniq());
        Resp c = ok(post("/api/v1/contracts", admin, Map.of("title", "Master agreement", "accountId", acc.toString(), "value", 90000, "startDate", "2026-01-01", "endDate", "2026-12-31", "terms", "Standard terms apply.")));
        UUID id = c.id();
        ok(post("/api/v1/contracts/" + id + "/submit", admin, Map.of()));
        ok(post("/api/v1/contracts/" + id + "/approve", admin, Map.of()));
        assertThat(post("/api/v1/contracts/" + id + "/sign", admin, Map.of("signedBy", "Pat", "signatureImage", "data:image/gif;base64,R0lGODlhAQABAAAAACw=")).status()).as("only PNG or JPEG").isEqualTo(422);
        assertThat(post("/api/v1/contracts/" + id + "/sign", admin, Map.of("signedBy", "Pat", "signatureImage", "data:image/png;base64,AAAA")).status()).as("magic bytes are checked").isEqualTo(422);
        Resp signed = ok(post("/api/v1/contracts/" + id + "/sign", admin, Map.of("signedBy", "Pat Signer", "signerEmail", "pat@x.example", "signatureImage", PNG)));
        assertThat(signed.text("status")).isEqualTo("SIGNED");
        Resp sigs = ok(get("/api/v1/contracts/" + id + "/signatures", admin));
        assertThat(sigs.body().path("signatures")).hasSize(1);
        assertThat(sigs.body().path("signatures").get(0).path("hasImage").asBoolean()).isTrue();
        assertThat(sigs.body().path("signatures").get(0).path("documentHash").asText()).hasSize(64).isEqualTo(sigs.body().path("currentHash").asText());
        Resp pdf = get("/api/v1/contracts/" + id + "/pdf", admin);
        assertThat(pdf.status()).isEqualTo(200);
        assertThat(new String(pdf.raw(), 0, 5)).isEqualTo("%PDF-");
        assertThat(pdf.raw().length).isGreaterThan(1500);
        // a different tenant cannot read the evidence or the PDF
        Session other = register("Spy " + uniq());
        assertThat(get("/api/v1/contracts/" + id + "/signatures", other).status()).isEqualTo(404);
        assertThat(get("/api/v1/contracts/" + id + "/pdf", other).status()).isEqualTo(404);
        // quotation, order and template output
        UUID opp = ok(post("/api/v1/opportunities", admin, Map.of("name", "Deal", "accountId", acc.toString(), "amount", 100))).id();
        Resp q = ok(post("/api/v1/quotations", admin, Map.of("name", "Offer", "opportunityId", opp.toString(), "lines", List.of(Map.of("description", "Licence – Pro", "quantity", 1, "unitPrice", 100, "discountPct", 0, "taxRate", 18)))));
        assertThat(new String(get("/api/v1/quotations/" + q.id() + "/pdf", admin).raw(), 0, 5)).isEqualTo("%PDF-");
        UUID order = ok(post("/api/v1/sales-orders", admin, Map.of("accountId", acc.toString(), "total", 100))).id();
        assertThat(new String(get("/api/v1/sales-orders/" + order + "/pdf", admin).raw(), 0, 5)).isEqualTo("%PDF-");
        Resp t = ok(post("/api/v1/document-templates", admin, Map.of("name", "Letter", "kind", "LETTER", "entityType", "opportunity", "body", "<p>Dear {{name}}</p><p>Thanks.</p>")));
        Resp tp = post("/api/v1/document-templates/" + t.id() + "/pdf", admin, Map.of("recordId", opp.toString()));
        assertThat(tp.status()).isEqualTo(200);
        assertThat(new String(tp.raw(), 0, 5)).isEqualTo("%PDF-");
        assertThat(get("/api/v1/quotations/" + UUID.randomUUID() + "/pdf", admin).status()).isEqualTo(404);
    }
}
