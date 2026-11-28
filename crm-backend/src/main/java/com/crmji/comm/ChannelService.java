package com.crmji.comm;

import com.crmji.audit.AuditService;
import com.crmji.enterprise.ChatService;
import com.crmji.integration.OutboxService;
import com.crmji.marketing.MailProvider;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * SMS, WhatsApp and e-mail messaging to contacts (SRS communication integrations). Every message, sent or received, is kept as a record against the contact.
 * Opt-outs are enforced: a contact flagged opt_out, or an address that replied STOP, is never messaged. Delivery depends on the configured gateway; with no
 * gateway the message is stored as LOGGED and the API says {@code delivered=false} so nobody mistakes it for a sent one.
 */
@Service
public class ChannelService {
    public record SendIn(String channel, UUID contactId, String to, String subject, String body, String entityType, UUID entityId) {}
    public record InboundIn(String channel, String from, String body, String providerRef) {}
    static final Set<String> CHANNELS = Set.of("SMS", "WHATSAPP", "EMAIL");
    static final Set<String> ENTITIES = Set.of("lead", "account", "contact", "opportunity", "ticket", "quotation", "contract");
    private static final Pattern PHONE = Pattern.compile("^\\+?[0-9]{8,15}$");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Set<String> STOP_WORDS = Set.of("STOP", "STOPALL", "UNSUBSCRIBE", "CANCEL", "END", "QUIT");

    private final JdbcClient jdbc;
    private final ChannelGateway gateway;
    private final MailProvider mail;
    private final AuditService audit;
    private final OutboxService outbox;
    private final ChatService chat;

    public ChannelService(JdbcClient jdbc, ChannelGateway gateway, MailProvider mail, AuditService audit, OutboxService outbox, ChatService chat) {
        this.jdbc = jdbc; this.gateway = gateway; this.mail = mail; this.audit = audit; this.outbox = outbox; this.chat = chat;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> config() {
        CrmPrincipal.require();
        return Map.of("smsWhatsapp", gateway.name(), "smsWhatsappDelivers", gateway.delivers(), "email", mail.name(), "emailDelivers", mail.delivers());
    }

    @Transactional
    public Map<String, Object> send(SendIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("channel.send");
        String channel = in.channel() == null ? "" : in.channel().toUpperCase();
        if (!CHANNELS.contains(channel)) throw ApiException.invalid("channel", "must be SMS, WHATSAPP or EMAIL");
        String body = in.body() == null ? "" : in.body().trim();
        if (body.isEmpty()) throw ApiException.invalid("body", "is required");
        if (body.length() > (channel.equals("EMAIL") ? 10000 : 1000)) throw ApiException.invalid("body", "is too long for " + channel);
        String subject = in.subject() == null ? null : in.subject().replaceAll("[\\r\\n]+", " ").trim();
        if (channel.equals("EMAIL") && (subject == null || subject.isEmpty())) throw ApiException.invalid("subject", "is required for e-mail");
        UUID contactId = in.contactId();
        String address = in.to() == null ? null : in.to().trim();
        if (contactId != null) {
            Map<String, Object> c = jdbc.sql("SELECT * FROM sales.contacts WHERE id = :id").param("id", contactId).query().listOfRows().stream().findFirst().orElseThrow(() -> ApiException.notFound("Contact"));
            if (Boolean.TRUE.equals(c.get("opt_out"))) throw ApiException.conflict("CONTACT_OPTED_OUT", "This contact has opted out of communication");
            if (address == null || address.isEmpty()) address = channel.equals("EMAIL") ? (String) c.get("email") : (c.get("mobile") != null ? (String) c.get("mobile") : (String) c.get("phone"));
        }
        if (address == null || address.isEmpty()) throw ApiException.invalid("to", "no " + (channel.equals("EMAIL") ? "e-mail address" : "phone number") + " to send to");
        address = channel.equals("EMAIL") ? normaliseEmail(address) : normalisePhone(address);
        if (jdbc.sql("SELECT count(*) FROM comm.opt_outs WHERE channel = :c AND address = :a").param("c", channel).param("a", address).query(Integer.class).single() > 0)
            throw ApiException.conflict("ADDRESS_OPTED_OUT", "This address asked not to be contacted on " + channel);
        if (jdbc.sql("SELECT count(*) FROM comm.channel_messages WHERE sent_by = :u AND direction = 'OUT' AND created_at > now() - interval '1 minute'").param("u", p.userId()).query(Integer.class).single() >= 30)
            throw new ApiException(429, "RATE_LIMITED", "Too many messages in a minute. Wait a little.");
        String entityType = in.entityType() == null ? null : in.entityType().toLowerCase();
        if (entityType != null && !ENTITIES.contains(entityType)) throw ApiException.invalid("entityType", "unknown record type");
        if ((entityType == null) != (in.entityId() == null)) throw ApiException.invalid("entityId", "give both entityType and entityId, or neither");

        String status, provider, ref = null, error = null;
        boolean delivered = false;
        try {
            if (channel.equals("EMAIL")) { ref = mail.send(address, subject, body, null); provider = mail.name(); delivered = mail.delivers(); }
            else { ChannelGateway.Result r = gateway.send(channel, address, body); provider = r.provider(); ref = r.reference(); delivered = r.delivered(); }
            status = delivered ? "SENT" : "LOGGED";
        } catch (RuntimeException e) { status = "FAILED"; provider = channel.equals("EMAIL") ? mail.name() : gateway.name(); error = String.valueOf(e.getMessage()); }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO comm.channel_messages (id, tenant_id, channel, direction, address, subject, body, status, provider, provider_ref, error, entity_type, entity_id, contact_id, sent_by)
            VALUES (:id, platform.current_tenant(), :ch, 'OUT', :a, :s, :b, :st, :pr, :ref, :err, :et, :ei, :c, :u)""")
            .param("id", id).param("ch", channel).param("a", address).param("s", subject).param("b", body).param("st", status).param("pr", provider).param("ref", ref).param("err", error)
            .param("et", entityType).param("ei", in.entityId()).param("c", contactId).param("u", p.userId()).update();
        audit.record("channel.message_sent", "channel_message", id, Map.of("channel", channel, "status", status, "address", mask(address)));
        if (!status.equals("FAILED")) outbox.publish("message.sent", "channel_message", id, Map.of("id", id, "channel", channel, "status", status));
        Map<String, Object> out = new LinkedHashMap<>(Rows.api(jdbc.sql("SELECT * FROM comm.channel_messages WHERE id = :id").param("id", id).query().singleRow()));
        out.put("delivered", delivered);
        return out;   // a FAILED attempt is kept as a record; the controller answers 502 so the caller knows
    }

    /** A message that arrived from a customer (called by a provider webhook through an API key). STOP-style replies add an opt-out. */
    @Transactional
    public Map<String, Object> inbound(InboundIn in) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("channel.send");
        String channel = in.channel() == null ? "" : in.channel().toUpperCase();
        if (!CHANNELS.contains(channel)) throw ApiException.invalid("channel", "must be SMS, WHATSAPP or EMAIL");
        if (in.body() == null || in.body().isBlank()) throw ApiException.invalid("body", "is required");
        if (in.body().length() > 10000) throw ApiException.invalid("body", "is too long");
        String address = channel.equals("EMAIL") ? normaliseEmail(in.from()) : normalisePhone(in.from());
        UUID contact = findContact(channel, address);
        UUID id = UUID.randomUUID();
        jdbc.sql("""
            INSERT INTO comm.channel_messages (id, tenant_id, channel, direction, address, body, status, provider, provider_ref, entity_type, entity_id, contact_id)
            VALUES (:id, platform.current_tenant(), :ch, 'IN', :a, :b, 'RECEIVED', 'WEBHOOK', :ref, :et, :c, :c)""")
            .param("id", id).param("ch", channel).param("a", address).param("b", in.body().trim()).param("ref", in.providerRef()).param("et", contact == null ? null : "contact").param("c", contact).update();
        boolean optedOut = STOP_WORDS.contains(in.body().trim().toUpperCase());
        if (optedOut) {
            jdbc.sql("INSERT INTO comm.opt_outs (tenant_id, channel, address) VALUES (platform.current_tenant(), :c, :a) ON CONFLICT DO NOTHING").param("c", channel).param("a", address).update();
            audit.record("channel.opt_out", "channel_message", id, Map.of("channel", channel, "address", mask(address)));
        }
        if (contact != null) {
            UUID ownerId = jdbc.sql("SELECT owner_id FROM sales.contacts WHERE id = :id").param("id", contact).query(UUID.class).optional().orElse(null);
            if (ownerId != null) chat.notify(ownerId, "message.received", "New " + channel.toLowerCase() + " message", in.body().length() > 140 ? in.body().substring(0, 140) : in.body(), "contact", contact);
        }
        outbox.publish("message.received", "channel_message", id, Map.of("id", id, "channel", channel, "matchedContact", contact != null));
        return Map.of("id", id, "matchedContact", contact != null, "optedOut", optedOut);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> messages(String entityType, UUID entityId, UUID contactId, String address, int size) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("channel.read");
        return Rows.api(jdbc.sql("""
            SELECT m.id, m.channel, m.direction, m.address, m.subject, m.body, m.status, m.provider, m.error, m.entity_type, m.entity_id, m.contact_id, m.created_at,
                   (SELECT full_name FROM identity.users u WHERE u.id = m.sent_by) AS sent_by_name
            FROM comm.channel_messages m
            WHERE (CAST(:et AS text) IS NULL OR m.entity_type = CAST(:et AS text)) AND (CAST(:ei AS uuid) IS NULL OR m.entity_id = CAST(:ei AS uuid))
              AND (CAST(:c AS uuid) IS NULL OR m.contact_id = CAST(:c AS uuid)) AND (CAST(:a AS text) IS NULL OR m.address = CAST(:a AS text))
            ORDER BY m.created_at DESC LIMIT :n""").param("et", entityType == null ? null : entityType.toLowerCase()).param("ei", entityId).param("c", contactId)
            .param("a", address == null || address.isBlank() ? null : (address.contains("@") ? address.trim().toLowerCase() : normalisePhone(address))).param("n", Math.max(1, Math.min(size, 200))).query().listOfRows());
    }

    private UUID findContact(String channel, String address) {
        if (channel.equals("EMAIL"))
            return jdbc.sql("SELECT id FROM sales.contacts WHERE lower(email) = :a ORDER BY created_at LIMIT 1").param("a", address).query(UUID.class).optional().orElse(null);
        String digits = address.replace("+", "");
        return jdbc.sql("""
            SELECT id FROM sales.contacts WHERE regexp_replace(coalesce(mobile, ''), '[^0-9]', '', 'g') = :d OR regexp_replace(coalesce(phone, ''), '[^0-9]', '', 'g') = :d
            ORDER BY created_at LIMIT 1""").param("d", digits).query(UUID.class).optional().orElse(null);
    }

    static String normalisePhone(String raw) {
        String s = raw == null ? "" : raw.replaceAll("[\\s().-]", "");
        if (!PHONE.matcher(s).matches()) throw ApiException.invalid("to", "is not a valid phone number; use the international format, e.g. +919876543210");
        return s;
    }
    static String normaliseEmail(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase();
        if (!EMAIL.matcher(s).matches() || s.length() > 254) throw ApiException.invalid("to", "is not a valid e-mail address");
        return s;
    }
    private static String mask(String a) { return a.length() <= 4 ? "****" : "****" + a.substring(a.length() - 4); }
}
