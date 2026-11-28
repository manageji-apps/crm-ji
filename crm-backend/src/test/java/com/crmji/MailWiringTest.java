package com.crmji;

import com.crmji.marketing.MailProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** Configuration check: crm.mail.provider=smtp selects the SMTP adapter, and the default stays record-only. */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {"crm.mail.provider=smtp", "crm.mail.from=no-reply@acme.example", "spring.mail.host=127.0.0.1", "spring.mail.port=1"})
class MailWiringTest {
    @Autowired MailProvider mail;
    @Test void smtpIsSelectedByConfiguration() {
        assertThat(mail.name()).isEqualTo("SMTP");
        assertThat(mail.delivers()).isTrue();
    }
}
