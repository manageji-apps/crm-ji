package com.crmji;

import com.crmji.marketing.MailProvider;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The SMTP adapter against a stand-in SMTP server: envelope, headers, body, refusal handling and header-injection resistance. */
class SmtpMailProviderTest {
    private ServerSocket server;
    private final List<String> transcript = new ArrayList<>();
    private volatile String rejectRcpt;

    private JavaMailSenderImpl start() throws Exception {
        server = new ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> {
            try {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                        PrintWriter out = new PrintWriter(s.getOutputStream(), true, StandardCharsets.UTF_8);
                        out.print("220 stand-in ESMTP\r\n"); out.flush();
                        String line; boolean data = false;
                        while ((line = in.readLine()) != null) {
                            if (data) { transcript.add("D:" + line); if (line.equals(".")) { data = false; out.print("250 queued\r\n"); out.flush(); } continue; }
                            transcript.add(line);
                            String u = line.toUpperCase();
                            if (u.startsWith("EHLO") || u.startsWith("HELO")) out.print("250 stand-in\r\n");
                            else if (u.startsWith("RCPT") && rejectRcpt != null && line.contains(rejectRcpt)) out.print("550 mailbox unavailable\r\n");
                            else if (u.startsWith("DATA")) { out.print("354 go\r\n"); data = true; }
                            else if (u.startsWith("QUIT")) { out.print("221 bye\r\n"); out.flush(); break; }
                            else out.print("250 ok\r\n");
                            out.flush();
                        }
                    }
                }
            } catch (Exception ignored) { }
        });
        t.setDaemon(true);
        t.start();
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost("127.0.0.1");
        sender.setPort(server.getLocalPort());
        sender.getJavaMailProperties().put("mail.smtp.connectiontimeout", "3000");
        sender.getJavaMailProperties().put("mail.smtp.timeout", "3000");
        return sender;
    }
    @AfterEach void stop() throws Exception { if (server != null) server.close(); }
    private String all() { return String.join("\n", transcript); }

    @Test
    void aMessageIsDeliveredToTheServerWithTheRightEnvelopeHeadersAndBody() throws Exception {
        MailProvider.SmtpMailProvider p = new MailProvider.SmtpMailProvider(start(), "Acme <no-reply@acme.example>");
        assertThat(p.delivers()).isTrue();
        assertThat(p.name()).isEqualTo("SMTP");
        String ref = p.send("ann@customer.test", "Hello Ann", "Hi Ann,\nBye\nhttp://x/unsub", "http://localhost:8095/api/v1/public/unsubscribe/tok123");
        assertThat(ref).startsWith("smtp-");
        String t = all();
        assertThat(t).contains("RCPT TO:<ann@customer.test>").contains("no-reply@acme.example");
        assertThat(t).contains("D:Subject: Hello Ann").contains("D:List-Unsubscribe: <http://localhost:8095/api/v1/public/unsubscribe/tok123>")
            .contains("D:List-Unsubscribe-Post: List-Unsubscribe=One-Click").contains("D:Hi Ann,");
    }

    @Test
    void aRefusedRecipientIsAnErrorSoItIsNeverCountedAsSent() throws Exception {
        MailProvider.SmtpMailProvider p = new MailProvider.SmtpMailProvider(start(), "no-reply@acme.example");
        rejectRcpt = "gone@customer.test";
        assertThatThrownBy(() -> p.send("gone@customer.test", "Hi", "body", null)).isInstanceOf(RuntimeException.class);
        assertThat(p.send("fine@customer.test", "Hi", "body", null)).startsWith("smtp-");
    }

    @Test
    void anUnreachableServerIsAnError() {
        JavaMailSenderImpl dead = new JavaMailSenderImpl();
        dead.setHost("127.0.0.1"); dead.setPort(1);
        dead.getJavaMailProperties().put("mail.smtp.connectiontimeout", "1000");
        assertThatThrownBy(() -> new MailProvider.SmtpMailProvider(dead, "a@b.test").send("x@y.test", "s", "b", null)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void recipientAndSubjectCannotInjectHeadersOrExtraRecipients() throws Exception {
        MailProvider.SmtpMailProvider p = new MailProvider.SmtpMailProvider(start(), "no-reply@acme.example");
        assertThatThrownBy(() -> p.send("a@x.test\r\nBcc: spy@evil.test", "s", "b", null)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> p.send("a@x.test, b@y.test", "s", "b", null)).isInstanceOf(RuntimeException.class);
        p.send("a@x.test", "Line one\r\nBcc: spy@evil.test", "b", null);
        assertThat(all()).doesNotContain("spy@evil.test\r\n").doesNotContain("D:Bcc:");
        assertThat(all()).contains("D:Subject: Line one Bcc: spy@evil.test");
    }

    @Test
    void smtpNeedsASenderAddress() {
        assertThatThrownBy(() -> new MailProvider.SmtpMailProvider(new JavaMailSenderImpl(), " ")).isInstanceOf(IllegalStateException.class);
    }
}
