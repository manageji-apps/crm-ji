package com.crmji.marketing;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

/**
 * Outbound e-mail seam (SRS 5.9 "subject to provider policies"). {@code crm.mail.provider=log} (default) only records the message in the
 * application log and delivers nothing; {@code smtp} hands it to the SMTP server configured with the standard {@code spring.mail.*}
 * properties. The campaign screens ask {@link #delivers()} so nobody mistakes a recorded send for a delivered one.
 */
public interface MailProvider {
    /**
     * @param unsubscribeUrl added as a List-Unsubscribe header (what mailbox providers show as the "unsubscribe" button); may be null
     * @return a provider-specific message reference
     * @throws RuntimeException when the message was not accepted: the caller must not treat the recipient as sent
     */
    String send(String to, String subject, String body, String unsubscribeUrl);
    String name();
    /** True when an accepted message really leaves this system. */
    default boolean delivers() { return false; }

    @Component
    @ConditionalOnProperty(name = "crm.mail.provider", havingValue = "log", matchIfMissing = true)
    class LoggingMailProvider implements MailProvider {
        private static final Logger log = LoggerFactory.getLogger(LoggingMailProvider.class);
        @Override public String send(String to, String subject, String body, String unsubscribeUrl) {
            log.info("MAIL (not delivered, no provider configured) to={} subject={} bytes={}", to, subject, body.length());
            return "log-" + java.util.UUID.randomUUID();
        }
        @Override public String name() { return "LOG_ONLY"; }
    }

    /** Plain-text mail over SMTP (STARTTLS / auth through spring.mail.*). The server accepting the message is not proof the recipient read it. */
    @Component
    @ConditionalOnProperty(name = "crm.mail.provider", havingValue = "smtp")
    class SmtpMailProvider implements MailProvider {
        private final JavaMailSender sender;
        private final String from;
        public SmtpMailProvider(JavaMailSender sender, @Value("${crm.mail.from:}") String from) {
            if (from == null || from.isBlank()) throw new IllegalStateException("crm.mail.from is required when crm.mail.provider=smtp");
            this.sender = sender; this.from = from;
        }
        @Override public String send(String to, String subject, String body, String unsubscribeUrl) {
            try {
                if (to.indexOf('\r') >= 0 || to.indexOf('\n') >= 0) throw new IllegalArgumentException("invalid recipient");
                MimeMessage m = sender.createMimeMessage();
                MimeMessageHelper h = new MimeMessageHelper(m, false, "UTF-8");
                h.setFrom(from);
                h.setTo(new InternetAddress(to, true).getAddress());       // strict parsing: refuses lists, comments and anything odd
                h.setSubject(subject.replaceAll("[\\r\\n]+", " "));
                h.setText(body, false);
                if (unsubscribeUrl != null) {
                    m.addHeader("List-Unsubscribe", "<" + unsubscribeUrl + ">");
                    m.addHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
                }
                sender.send(m);
                return "smtp-" + m.getMessageID();
            } catch (RuntimeException e) { throw e;
            } catch (Exception e) { throw new IllegalStateException("mail not accepted: " + e.getMessage(), e); }
        }
        @Override public String name() { return "SMTP"; }
        @Override public boolean delivers() { return true; }
    }
}
