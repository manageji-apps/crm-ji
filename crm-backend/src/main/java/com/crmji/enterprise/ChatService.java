package com.crmji.enterprise;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.CrudService;
import com.crmji.shared.EntityRegistry;
import com.crmji.shared.Rows;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Communication hub (SRS 11.2, 11.3): channels, direct messages and contextual chat attached to a CRM record, with threads, mentions, reactions,
 * pinning, search, edit / delete with kept history, read tracking and in-app notifications. A record conversation is open to everybody who may see
 * the record (checked through the same CRUD visibility rules as the record itself); private channels are visible to members only.
 */
@Service
public class ChatService {
    private static final Map<String, String> RECORD_RESOURCE = Map.of("lead", "leads", "account", "accounts", "contact", "contacts", "opportunity", "opportunities",
        "contract", "contracts", "order", "sales-orders");
    private final JdbcClient jdbc;
    private final CrudService crud;
    private final EntityRegistry reg;
    private final AuditService audit;
    private final com.crmji.support.TicketService tickets;
    private final com.crmji.quotes.QuotationService quotes;

    public ChatService(JdbcClient jdbc, CrudService crud, EntityRegistry reg, AuditService audit, com.crmji.support.TicketService tickets, com.crmji.quotes.QuotationService quotes) {
        this.jdbc = jdbc; this.crud = crud; this.reg = reg; this.audit = audit; this.tickets = tickets; this.quotes = quotes;
    }

    public record ConversationIn(String kind, String name, List<UUID> members, String entityType, UUID entityId) {}
    public record MessageIn(String body, UUID parentId, List<UUID> mentions, List<UUID> documentIds) {}

    private CrmPrincipal me() { CrmPrincipal p = CrmPrincipal.require(); p.need("chat.use"); return p; }

    // ------------------------------------------------------------------ conversations
    @Transactional
    public Map<String, Object> open(ConversationIn in) {
        CrmPrincipal p = me();
        String kind = in.kind() == null ? "" : in.kind();
        List<UUID> members = in.members() == null ? List.of() : in.members().stream().distinct().filter(u -> !u.equals(p.userId())).toList();
        UUID id;
        switch (kind) {
            case "PUBLIC", "PRIVATE" -> {
                if (in.name() == null || in.name().isBlank()) throw ApiException.invalid("name", "is required for a channel");
                id = create(kind, in.name().trim(), null, null, p);
            }
            case "DIRECT" -> {
                if (members.size() != 1) throw ApiException.invalid("members", "a direct conversation needs exactly one other person");
                UUID other = members.get(0);
                requireUser(other);
                List<UUID> existing = jdbc.sql("""
                    SELECT c.id FROM comm.conversations c WHERE c.kind = 'DIRECT'
                      AND (SELECT count(*) FROM comm.conversation_members m WHERE m.conversation_id = c.id) = 2
                      AND EXISTS (SELECT 1 FROM comm.conversation_members m WHERE m.conversation_id = c.id AND m.user_id = :a)
                      AND EXISTS (SELECT 1 FROM comm.conversation_members m WHERE m.conversation_id = c.id AND m.user_id = :b)""")
                    .param("a", p.userId()).param("b", other).query(UUID.class).list();
                id = existing.isEmpty() ? create("DIRECT", null, null, null, p) : existing.get(0);
            }
            case "RECORD" -> {
                if (in.entityType() == null || !(RECORD_RESOURCE.containsKey(in.entityType()) || Set.of("ticket", "quotation").contains(in.entityType())))
                    throw ApiException.invalid("entityType", "must be one of lead, account, contact, opportunity, quotation, ticket, contract, order");
                if (in.entityId() == null) throw ApiException.invalid("entityId", "is required");
                assertRecordVisible(in.entityType(), in.entityId());
                List<UUID> existing = jdbc.sql("SELECT id FROM comm.conversations WHERE kind = 'RECORD' AND entity_type = :t AND entity_id = :i")
                    .param("t", in.entityType()).param("i", in.entityId()).query(UUID.class).list();
                id = existing.isEmpty() ? create("RECORD", null, in.entityType(), in.entityId(), p) : existing.get(0);
            }
            default -> throw ApiException.invalid("kind", "must be PUBLIC, PRIVATE, DIRECT or RECORD");
        }
        join(id, p.userId());
        for (UUID u : members) { requireUser(u); join(id, u); }
        return conversation(id, p);
    }

    private UUID create(String kind, String name, String entityType, UUID entityId, CrmPrincipal p) {
        UUID id = jdbc.sql("""
            INSERT INTO comm.conversations (tenant_id, kind, name, entity_type, entity_id, created_by, updated_by)
            VALUES (:t, :k, :n, :et, :ei, :me, :me) RETURNING id""")
            .param("t", com.crmji.shared.TenantContext.require()).param("k", kind).param("n", name).param("et", entityType).param("ei", entityId).param("me", p.userId()).query(UUID.class).single();
        audit.record("conversation.created", "conversation", id, Map.of("kind", kind));
        return id;
    }
    private void join(UUID conversation, UUID user) {
        jdbc.sql("INSERT INTO comm.conversation_members (tenant_id, conversation_id, user_id) VALUES (:t, :c, :u) ON CONFLICT DO NOTHING")
            .param("t", com.crmji.shared.TenantContext.require()).param("c", conversation).param("u", user).update();
    }
    private void requireUser(UUID u) {
        if (jdbc.sql("SELECT count(*) FROM identity.users WHERE id = :u AND status <> 'DEACTIVATED'").param("u", u).query(Long.class).single() == 0) throw ApiException.invalid("members", "contains an unknown or inactive user");
    }
    private void assertRecordVisible(String type, UUID id) {
        if (type.equals("ticket")) tickets.get(id);
        else if (type.equals("quotation")) quotes.get(id);
        else crud.get(reg.require(RECORD_RESOURCE.get(type)), id);          // 404 / 403 exactly as for the record itself
    }

    /** Conversation row if the caller may use it, else 404 (existence is not revealed). Record conversations re-check the record's visibility every time. */
    private Map<String, Object> accessible(UUID id, CrmPrincipal p) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM comm.conversations WHERE id = :id").param("id", id).query().listOfRows();
        if (rows.isEmpty()) throw ApiException.notFound("Conversation");
        Map<String, Object> c = rows.get(0);
        String kind = (String) c.get("kind");
        boolean member = jdbc.sql("SELECT count(*) FROM comm.conversation_members WHERE conversation_id = :c AND user_id = :u").param("c", id).param("u", p.userId()).query(Long.class).single() > 0;
        switch (kind) {
            case "PUBLIC" -> {}
            case "PRIVATE", "DIRECT" -> { if (!member && !(kind.equals("PRIVATE") && p.has("chat.admin"))) throw ApiException.notFound("Conversation"); }
            default -> { try { assertRecordVisible((String) c.get("entity_type"), (UUID) c.get("entity_id")); } catch (ApiException e) { throw ApiException.notFound("Conversation"); } }
        }
        return c;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String kind) {
        CrmPrincipal p = me();
        List<Map<String, Object>> rows = jdbc.sql("""
            SELECT c.id, c.kind, c.name, c.entity_type, c.entity_id, c.archived, c.created_at,
              (SELECT max(m.created_at) FROM comm.messages m WHERE m.conversation_id = c.id AND m.deleted_at IS NULL) AS last_message_at,
              (SELECT count(*) FROM comm.messages m WHERE m.conversation_id = c.id AND m.deleted_at IS NULL AND m.author_id <> :me
                 AND m.created_at > COALESCE((SELECT x.last_read_at FROM comm.conversation_members x WHERE x.conversation_id = c.id AND x.user_id = :me), 'epoch')) AS unread,
              (SELECT string_agg(u.full_name, ', ' ORDER BY u.full_name) FROM comm.conversation_members x JOIN identity.users u ON u.id = x.user_id
                 WHERE x.conversation_id = c.id AND x.user_id <> :me) AS others
            FROM comm.conversations c
            WHERE NOT c.archived AND (CAST(:kind AS text) IS NULL OR c.kind = CAST(:kind AS text))
              AND (c.kind = 'PUBLIC' OR EXISTS (SELECT 1 FROM comm.conversation_members m WHERE m.conversation_id = c.id AND m.user_id = :me))
            ORDER BY last_message_at DESC NULLS LAST, c.created_at DESC LIMIT 200""").param("me", p.userId()).param("kind", kind == null || kind.isBlank() ? null : kind).query().listOfRows();
        return Rows.api(rows);
    }

    private Map<String, Object> conversation(UUID id, CrmPrincipal p) {
        Map<String, Object> c = accessible(id, p);
        Map<String, Object> out = new LinkedHashMap<>(Rows.api(c));
        out.put("members", Rows.api(jdbc.sql("SELECT u.id, u.full_name FROM comm.conversation_members m JOIN identity.users u ON u.id = m.user_id WHERE m.conversation_id = :c ORDER BY u.full_name")
            .param("c", id).query().listOfRows()));
        return out;
    }
    @Transactional(readOnly = true) public Map<String, Object> get(UUID id) { return conversation(id, me()); }

    @Transactional
    public Map<String, Object> addMember(UUID id, UUID user) {
        CrmPrincipal p = me();
        Map<String, Object> c = accessible(id, p);
        if ("DIRECT".equals(c.get("kind"))) throw ApiException.conflict("INVALID_STATE", "People cannot be added to a direct conversation");
        requireUser(user);
        join(id, user);
        notify(user, "CHAT_ADDED", p.name() + " added you to a conversation", (String) c.get("name"), "conversation", id);
        return conversation(id, p);
    }

    @Transactional
    public void archive(UUID id) {
        CrmPrincipal p = me();
        p.need("chat.admin");
        accessible(id, p);
        jdbc.sql("UPDATE comm.conversations SET archived = true, updated_at = now(), updated_by = :me, version = version + 1 WHERE id = :id").param("me", p.userId()).param("id", id).update();
        audit.record("conversation.archived", "conversation", id, Map.of());
    }

    @Transactional
    public void markRead(UUID id) {
        CrmPrincipal p = me();
        accessible(id, p);
        join(id, p.userId());
        jdbc.sql("UPDATE comm.conversation_members SET last_read_at = now() WHERE conversation_id = :c AND user_id = :u").param("c", id).param("u", p.userId()).update();
    }

    // ------------------------------------------------------------------ messages
    @Transactional(readOnly = true)
    public Map<String, Object> messages(UUID conversation, int page, int size) {
        CrmPrincipal p = me();
        accessible(conversation, p);
        int sz = Math.min(100, Math.max(1, size)), pg = Math.max(0, page);
        long total = jdbc.sql("SELECT count(*) FROM comm.messages WHERE conversation_id = :c").param("c", conversation).query(Long.class).single();
        List<Map<String, Object>> rows = jdbc.sql(MESSAGE_SELECT + " WHERE m.conversation_id = :c ORDER BY m.created_at DESC LIMIT :l OFFSET :o")
            .param("c", conversation).param("l", sz).param("o", (long) pg * sz).query().listOfRows();
        return Rows.pageOf(rows.stream().map(this::view).toList(), pg, sz, total);
    }
    private static final String MESSAGE_SELECT = "SELECT m.id, m.conversation_id, m.author_id, (SELECT u.full_name FROM identity.users u WHERE u.id = m.author_id) AS author_name, "
        + "CASE WHEN m.deleted_at IS NULL THEN m.body ELSE NULL END AS body, m.parent_id, m.mentions, m.document_ids, m.reactions, m.pinned, m.edited_at, m.deleted_at, m.created_at FROM comm.messages m";
    private Map<String, Object> view(Map<String, Object> r) { return Rows.api(r); }

    @Transactional
    public Map<String, Object> post(UUID conversation, MessageIn in) {
        CrmPrincipal p = me();
        Map<String, Object> c = accessible(conversation, p);
        if ((Boolean) c.get("archived")) throw ApiException.conflict("ARCHIVED", "This conversation is archived");
        if (in.body() == null || in.body().isBlank()) throw ApiException.invalid("body", "is required");
        if (in.body().length() > 8000) throw ApiException.invalid("body", "is too long (8000 characters at most)");
        if (in.parentId() != null && jdbc.sql("SELECT count(*) FROM comm.messages WHERE id = :p AND conversation_id = :c").param("p", in.parentId()).param("c", conversation).query(Long.class).single() == 0)
            throw ApiException.invalid("parentId", "is not a message of this conversation");
        List<UUID> mentions = in.mentions() == null ? List.of() : in.mentions().stream().distinct().toList();
        for (UUID u : mentions) requireUser(u);
        List<UUID> docs = in.documentIds() == null ? List.of() : in.documentIds();
        for (UUID d : docs) if (jdbc.sql("SELECT count(*) FROM documents.documents WHERE id = :d").param("d", d).query(Long.class).single() == 0) throw ApiException.invalid("documentIds", "contains a document you cannot use");
        join(conversation, p.userId());
        UUID id = jdbc.sql("""
            INSERT INTO comm.messages (tenant_id, conversation_id, author_id, body, parent_id, mentions, document_ids)
            VALUES (:t, :c, :a, :b, :p, CAST(:m AS uuid[]), CAST(:d AS uuid[])) RETURNING id""")
            .param("t", com.crmji.shared.TenantContext.require()).param("c", conversation).param("a", p.userId()).param("b", in.body().trim()).param("p", in.parentId())
            .param("m", "{" + String.join(",", mentions.stream().map(UUID::toString).toList()) + "}").param("d", "{" + String.join(",", docs.stream().map(UUID::toString).toList()) + "}").query(UUID.class).single();
        jdbc.sql("UPDATE comm.conversation_members SET last_read_at = now() WHERE conversation_id = :c AND user_id = :u").param("c", conversation).param("u", p.userId()).update();
        String label = c.get("name") != null ? (String) c.get("name") : "a conversation";
        for (UUID u : mentions) if (!u.equals(p.userId())) notify(u, "MENTION", p.name() + " mentioned you in " + label, preview(in.body()), (String) c.get("entity_type") == null ? "conversation" : (String) c.get("entity_type"),
            c.get("entity_id") == null ? conversation : (UUID) c.get("entity_id"));
        for (Object u : jdbc.sql("SELECT user_id FROM comm.conversation_members WHERE conversation_id = :c AND user_id <> :me AND NOT (user_id = ANY (CAST(:m AS uuid[])))")
            .param("c", conversation).param("me", p.userId()).param("m", "{" + String.join(",", mentions.stream().map(UUID::toString).toList()) + "}").query(UUID.class).list())
            if ("DIRECT".equals(c.get("kind"))) notify((UUID) u, "DIRECT_MESSAGE", "Message from " + p.name(), preview(in.body()), "conversation", conversation);
        return view(jdbc.sql(MESSAGE_SELECT + " WHERE m.id = :id").param("id", id).query().singleRow());
    }

    @Transactional
    public Map<String, Object> edit(UUID id, String body) {
        CrmPrincipal p = me();
        Map<String, Object> m = message(id, p);
        if (!p.userId().equals(m.get("author_id"))) throw ApiException.forbidden("Only the author can edit a message");
        if (m.get("deleted_at") != null) throw ApiException.conflict("INVALID_STATE", "A deleted message cannot be edited");
        if (body == null || body.isBlank() || body.length() > 8000) throw ApiException.invalid("body", "must have 1 to 8000 characters");
        jdbc.sql("INSERT INTO comm.message_history (tenant_id, message_id, action, old_body, actor_id) VALUES (:t, :m, 'EDIT', :b, :a)")
            .param("t", com.crmji.shared.TenantContext.require()).param("m", id).param("b", m.get("body")).param("a", p.userId()).update();
        jdbc.sql("UPDATE comm.messages SET body = :b, edited_at = now() WHERE id = :id").param("b", body.trim()).param("id", id).update();
        return view(jdbc.sql(MESSAGE_SELECT + " WHERE m.id = :id").param("id", id).query().singleRow());
    }

    @Transactional
    public void delete(UUID id) {
        CrmPrincipal p = me();
        Map<String, Object> m = message(id, p);
        if (!p.userId().equals(m.get("author_id")) && !p.has("chat.admin")) throw ApiException.forbidden("Only the author or a chat administrator can delete a message");
        if (m.get("deleted_at") != null) return;
        jdbc.sql("INSERT INTO comm.message_history (tenant_id, message_id, action, old_body, actor_id) VALUES (:t, :m, 'DELETE', :b, :a)")
            .param("t", com.crmji.shared.TenantContext.require()).param("m", id).param("b", m.get("body")).param("a", p.userId()).update();
        jdbc.sql("UPDATE comm.messages SET deleted_at = now(), pinned = false WHERE id = :id").param("id", id).update();
        audit.record("message.deleted", "message", id, Map.of("conversationId", m.get("conversation_id")));
    }

    @Transactional
    public Map<String, Object> react(UUID id, String emoji) {
        CrmPrincipal p = me();
        message(id, p);
        if (emoji == null || emoji.isBlank() || emoji.length() > 16) throw ApiException.invalid("emoji", "is required (16 characters at most)");
        // toggle: add the caller to the emoji's list, or remove them if already there
        jdbc.sql("""
            UPDATE comm.messages SET reactions = CASE
              WHEN COALESCE(reactions -> :e, '[]'::jsonb) @> to_jsonb(CAST(:u AS text))
                THEN jsonb_set(reactions, ARRAY[:e], COALESCE((SELECT jsonb_agg(x) FROM jsonb_array_elements(reactions -> :e) x WHERE x <> to_jsonb(CAST(:u AS text))), '[]'::jsonb))
              ELSE jsonb_set(reactions, ARRAY[:e], COALESCE(reactions -> :e, '[]'::jsonb) || to_jsonb(CAST(:u AS text)), true) END
            WHERE id = :id AND deleted_at IS NULL""").param("e", emoji.trim()).param("u", p.userId().toString()).param("id", id).update();
        return view(jdbc.sql(MESSAGE_SELECT + " WHERE m.id = :id").param("id", id).query().singleRow());
    }

    @Transactional
    public Map<String, Object> pin(UUID id, boolean pinned) {
        CrmPrincipal p = me();
        message(id, p);
        jdbc.sql("UPDATE comm.messages SET pinned = :p WHERE id = :id AND deleted_at IS NULL").param("p", pinned).param("id", id).update();
        return view(jdbc.sql(MESSAGE_SELECT + " WHERE m.id = :id").param("id", id).query().singleRow());
    }

    /** Full-text search over messages the caller can read (channels they belong to, public channels, record chats on records they can see). */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> search(String q) {
        CrmPrincipal p = me();
        if (q == null || q.trim().length() < 2) throw ApiException.invalid("q", "must have at least 2 characters");
        List<Map<String, Object>> rows = jdbc.sql("""
            SELECT m.id, m.conversation_id, c.kind, c.name, c.entity_type, c.entity_id, m.author_id, (SELECT u.full_name FROM identity.users u WHERE u.id = m.author_id) AS author_name,
                   m.body, m.created_at
            FROM comm.messages m JOIN comm.conversations c ON c.id = m.conversation_id
            WHERE m.deleted_at IS NULL AND m.tsv @@ plainto_tsquery('simple', :q)
              AND (c.kind = 'PUBLIC' OR c.kind = 'RECORD' OR EXISTS (SELECT 1 FROM comm.conversation_members x WHERE x.conversation_id = c.id AND x.user_id = :me))
            ORDER BY m.created_at DESC LIMIT 60""").param("q", q.trim()).param("me", p.userId()).query().listOfRows();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {                                // record chats: drop the ones whose record the caller cannot see
            if ("RECORD".equals(r.get("kind"))) { try { assertRecordVisible((String) r.get("entity_type"), (UUID) r.get("entity_id")); } catch (ApiException e) { continue; } }
            out.add(Rows.api(r));
            if (out.size() >= 30) break;
        }
        return out;
    }

    private Map<String, Object> message(UUID id, CrmPrincipal p) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM comm.messages WHERE id = :id FOR UPDATE").param("id", id).query().listOfRows();
        if (rows.isEmpty()) throw ApiException.notFound("Message");
        accessible((UUID) rows.get(0).get("conversation_id"), p);
        return rows.get(0);
    }
    private static String preview(String s) { String t = s.trim().replaceAll("\\s+", " "); return t.length() > 140 ? t.substring(0, 140) + "…" : t; }

    // ------------------------------------------------------------------ notifications
    public void notify(UUID user, String kind, String title, String body, String entityType, UUID entityId) {
        jdbc.sql("INSERT INTO comm.notifications (tenant_id, user_id, kind, title, body, entity_type, entity_id) VALUES (:t, :u, :k, :ti, :b, :et, :ei)")
            .param("t", com.crmji.shared.TenantContext.require()).param("u", user).param("k", kind).param("ti", title).param("b", body).param("et", entityType).param("ei", entityId).update();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> notifications(boolean unreadOnly, int size) {
        CrmPrincipal p = CrmPrincipal.require();
        List<Map<String, Object>> rows = jdbc.sql("SELECT id, kind, title, body, entity_type, entity_id, read_at, created_at FROM comm.notifications WHERE user_id = :u AND (NOT :unread OR read_at IS NULL) ORDER BY created_at DESC LIMIT :l")
            .param("u", p.userId()).param("unread", unreadOnly).param("l", Math.min(100, Math.max(1, size))).query().listOfRows();
        long unread = jdbc.sql("SELECT count(*) FROM comm.notifications WHERE user_id = :u AND read_at IS NULL").param("u", p.userId()).query(Long.class).single();
        return Map.of("unread", unread, "items", Rows.api(rows));
    }

    @Transactional
    public void readNotification(UUID id) {
        jdbc.sql("UPDATE comm.notifications SET read_at = COALESCE(read_at, now()) WHERE id = :id AND user_id = :u").param("id", id).param("u", CrmPrincipal.require().userId()).update();
    }
    @Transactional
    public int readAllNotifications() {
        return jdbc.sql("UPDATE comm.notifications SET read_at = now() WHERE user_id = :u AND read_at IS NULL").param("u", CrmPrincipal.require().userId()).update();
    }

    /** Message retention (SRS 11.2): deletes messages older than the conversation's retention_days. Called by the monitor. */
    @Transactional
    public int applyRetention() {
        return jdbc.sql("DELETE FROM comm.messages m USING comm.conversations c WHERE c.id = m.conversation_id AND c.retention_days IS NOT NULL AND m.created_at < now() - make_interval(days => c.retention_days)").update();
    }
}
