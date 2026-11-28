package com.crmji;

import com.crmji.marketing.MailProvider;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** Campaign sending when a real provider is connected: refused messages are failures, retried by the next send, and never counted as sent. */
class MarketingDeliveryTest extends ApiTestBase {
    @MockitoBean MailProvider mail;

    @Test
    void refusedMessagesAreFailuresAndOnlyThoseAreRetried() throws Exception {
        AtomicBoolean serverUp = new AtomicBoolean(false);
        when(mail.name()).thenReturn("SMTP");
        when(mail.delivers()).thenReturn(true);
        when(mail.send(anyString(), anyString(), anyString(), anyString())).thenAnswer(i -> {
            String to = i.getArgument(0);
            if (to.startsWith("bad") && !serverUp.get()) throw new IllegalStateException("550 mailbox unavailable");
            return "ref-" + to;
        });
        Session admin = register("Mk Deliver " + uniq());
        UUID template = UUID.fromString(get("/api/v1/email-templates", admin).body().path("items").get(0).path("id").asText());
        Resp c = post("/api/v1/campaigns", admin, Map.of("name", "Real send " + uniq(), "channel", "EMAIL", "templateId", template.toString()));
        patch("/api/v1/campaigns/" + c.id(), admin, Map.of("status", "ACTIVE", "version", c.body().path("version").asInt()));
        UUID good = post("/api/v1/leads", admin, Map.of("name", "Good", "email", "good@x.test", "consentMarketing", true)).id();
        UUID bad = post("/api/v1/leads", admin, Map.of("name", "Bad", "email", "bad@x.test", "consentMarketing", true)).id();
        post("/api/v1/campaigns/" + c.id() + "/members", admin, Map.of("leadIds", List.of(good.toString(), bad.toString())));

        Resp first = post("/api/v1/campaigns/" + c.id() + "/send", admin, Map.of());
        assertThat(first.status()).as(first.body().toString()).isEqualTo(200);
        assertThat(first.body().path("sent").asInt()).isEqualTo(1);
        assertThat(first.body().path("failed").asInt()).isEqualTo(1);
        assertThat(first.body().path("delivered").asBoolean()).isTrue();
        assertThat(owner.queryForObject("SELECT status FROM marketing.campaign_members WHERE campaign_id = ? AND lead_id = ?", String.class, c.id(), bad)).as("not sent").isEqualTo("ADDED");
        assertThat(owner.queryForObject("SELECT count(*) FROM marketing.campaign_events WHERE campaign_id = ? AND kind = 'FAILED' AND detail LIKE '%550%'", Long.class, c.id())).isEqualTo(1);

        serverUp.set(true);       // the problem is fixed: the next send picks up only the one that failed
        Resp second = post("/api/v1/campaigns/" + c.id() + "/send", admin, Map.of());
        assertThat(second.body().path("sent").asInt()).isEqualTo(1);
        assertThat(second.body().path("failed").asInt()).isZero();
        Resp third = post("/api/v1/campaigns/" + c.id() + "/send", admin, Map.of());
        assertThat(third.body().path("sent").asInt()).as("nobody is mailed twice").isZero();
        org.mockito.Mockito.verify(mail, org.mockito.Mockito.times(1)).send(eq("good@x.test"), anyString(), anyString(), anyString());
        assertThat(get("/api/v1/marketing/mail-status", admin).body().path("delivers").asBoolean()).isTrue();
    }
}
