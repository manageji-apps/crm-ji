package com.crmji.documents;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Evidence for electronic signatures: who signed, what exact content (SHA-256 of the canonical document text), when, from which address and with which
 * stated intent. Rows are append-only. {@link #verify} recomputes the hash, so a contract edited after signing shows its signatures as no longer matching.
 * This is a simple electronic signature (typed name or drawn image plus an audit trail); it is not a qualified or certificate-based signature.
 */
@Service
public class SignatureService {
    static final int MAX_IMAGE_BYTES = 200_000;
    private final JdbcClient jdbc;
    private final AuditService audit;
    public SignatureService(JdbcClient jdbc, AuditService audit) { this.jdbc = jdbc; this.audit = audit; }

    /** Canonical text of a contract row (snake_case keys as stored): everything a signer is agreeing to. */
    public static String contractText(Map<String, Object> c) {
        return String.join("|", "contract", s(c.get("number")), s(c.get("contract_version")), s(c.get("title")), s(c.get("account_id")), s(c.get("start_date")), s(c.get("end_date")),
            s(c.get("value")), s(c.get("currency")), s(c.get("terms")));
    }
    /** Canonical text of a quotation row and its lines. */
    public static String quotationText(Map<String, Object> q, List<Map<String, Object>> lines) {
        StringBuilder sb = new StringBuilder(String.join("|", "quotation", s(q.get("number")), s(q.get("version")), s(q.get("account_id")), s(q.get("currency")), s(q.get("total")), s(q.get("terms"))));
        for (Map<String, Object> l : lines) sb.append('\n').append(String.join("|", s(l.get("description")), s(l.get("quantity")), s(l.get("unit_price")), s(l.get("discount_pct")), s(l.get("tax_rate")), s(l.get("line_total"))));
        return sb.toString();
    }
    private static String s(Object o) { return o == null ? "" : o.toString(); }
    public static String hash(String canonical) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Validates a drawn signature: a PNG or JPEG data URL of limited size. Returns the cleaned data URL or null. */
    public static String cleanImage(Object raw) {
        if (raw == null || raw.toString().isBlank()) return null;
        String v = raw.toString().trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^data:image/(png|jpeg);base64,([A-Za-z0-9+/=]+)$").matcher(v);
        if (!m.matches()) throw ApiException.invalid("signatureImage", "must be a PNG or JPEG data URL");
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(m.group(2)); } catch (IllegalArgumentException e) { throw ApiException.invalid("signatureImage", "is not valid base64"); }
        if (bytes.length > MAX_IMAGE_BYTES) throw ApiException.invalid("signatureImage", "is larger than 200 KB");
        boolean png = bytes.length > 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
        boolean jpg = bytes.length > 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8;
        if (!png && !jpg) throw ApiException.invalid("signatureImage", "is not a PNG or JPEG image");
        return v;
    }

    public UUID record(String entityType, UUID entityId, String signerName, String signerEmail, String kind, UUID userId, String image, String documentHash, String intent) {
        if (signerName == null || signerName.isBlank()) throw ApiException.invalid("signedBy", "is required");
        UUID id = UUID.randomUUID();
        String ip = null, ua = null;
        RequestAttributes ra = RequestContextHolder.getRequestAttributes();
        if (ra instanceof ServletRequestAttributes sra) { HttpServletRequest r = sra.getRequest(); ip = r.getRemoteAddr(); ua = r.getHeader("User-Agent"); if (ua != null && ua.length() > 300) ua = ua.substring(0, 300); }
        jdbc.sql("""
            INSERT INTO documents.signatures (id, tenant_id, entity_type, entity_id, signer_name, signer_email, signer_kind, signer_user_id, intent, document_hash, signature_image, source_ip, user_agent)
            VALUES (:id, platform.current_tenant(), :et, :eid, :n, :e, :k, :u, coalesce(:i, 'I have read and agree to this document'), :h, :img, :ip, :ua)""")
            .param("id", id).param("et", entityType).param("eid", entityId).param("n", signerName.trim()).param("e", signerEmail).param("k", kind).param("u", userId)
            .param("i", intent).param("h", documentHash).param("img", image).param("ip", ip).param("ua", ua).update();
        audit.record("signature.recorded", entityType, entityId, Map.of("signer", signerName.trim(), "kind", kind, "hash", documentHash));
        return id;
    }

    /** Signatures of an entity, each flagged with whether the document still matches what was signed. */
    public List<Map<String, Object>> verify(String entityType, UUID entityId, String currentHash) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.sql("""
            SELECT id, signer_name, signer_email, signer_kind, intent, document_hash, (signature_image IS NOT NULL) AS has_image, source_ip, signed_at
            FROM documents.signatures WHERE entity_type = :t AND entity_id = :e ORDER BY signed_at""").param("t", entityType).param("e", entityId).query().listOfRows()) {
            Map<String, Object> m = new LinkedHashMap<>(Rows.api(r));
            m.put("matchesCurrentDocument", currentHash.equals(r.get("document_hash")));
            out.add(m);
        }
        return out;
    }

    public List<Map<String, Object>> raw(String entityType, UUID entityId) {
        return jdbc.sql("SELECT * FROM documents.signatures WHERE entity_type = :t AND entity_id = :e ORDER BY signed_at").param("t", entityType).param("e", entityId).query().listOfRows();
    }
    static boolean staff() { CrmPrincipal p = CrmPrincipal.current(); return p != null; }
}
