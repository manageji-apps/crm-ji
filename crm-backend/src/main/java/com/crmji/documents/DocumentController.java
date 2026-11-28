package com.crmji.documents;

import com.crmji.audit.AuditService;
import com.crmji.integration.OutboxService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.Rows;
import com.crmji.shared.TenantContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Year;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * Document upload / retrieval (SRS 5.12). Metadata in PostgreSQL, bytes in object storage under a tenant-scoped key.
 * A RESTRICTED document is visible to its owner and to users with document.all; TENANT documents to every document reader.
 */
@RestController
@RequestMapping("/api/v1/documents")
public class DocumentController {
    private static final Set<String> EXTENSIONS = Set.of("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "png", "jpg", "jpeg", "gif");
    private static final String SCOPE = " AND (d.visibility = 'TENANT' OR d.owner_id = :me OR CAST(:all AS boolean))";

    private final JdbcClient jdbc;
    private final ObjectStore store;
    private final FileScanner scanner;
    private final AuditService audit;
    private final OutboxService outbox;
    private final long maxBytes;

    public DocumentController(JdbcClient jdbc, ObjectStore store, FileScanner scanner, AuditService audit, OutboxService outbox,
                              @Value("${crm.storage.max-bytes:10485760}") long maxBytes) {
        this.jdbc = jdbc; this.store = store; this.scanner = scanner; this.audit = audit; this.outbox = outbox; this.maxBytes = maxBytes;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Transactional
    public ResponseEntity<Map<String, Object>> upload(@RequestParam("file") MultipartFile file, @RequestParam(required = false) String name,
                                                      @RequestParam(required = false) String category, @RequestParam(defaultValue = "RESTRICTED") String visibility,
                                                      @RequestParam(required = false) UUID accountId, @RequestParam(required = false) UUID contactId,
                                                      @RequestParam(required = false) UUID opportunityId, @RequestParam(required = false) UUID leadId,
                                                      @RequestParam(required = false) UUID parentDocumentId, @RequestParam(required = false) UUID ticketId) throws IOException {
        CrmPrincipal p = CrmPrincipal.require();
        // a file attached to a ticket needs only the right to work that ticket; any other upload needs document.write
        if (ticketId != null) checkTicket(ticketId, p); else p.need("document.write");
        if (!Set.of("RESTRICTED", "TENANT").contains(visibility)) throw ApiException.invalid("visibility", "must be RESTRICTED or TENANT");
        if (file.isEmpty()) throw ApiException.invalid("file", "is empty");
        if (file.getSize() > maxBytes) throw new ApiException(413, "FILE_TOO_LARGE", "File is larger than the allowed size");
        String original = sanitize(file.getOriginalFilename());
        String ext = original.contains(".") ? original.substring(original.lastIndexOf('.') + 1).toLowerCase() : "";
        if (!EXTENSIONS.contains(ext)) throw ApiException.invalid("file", "file type ." + ext + " is not allowed");
        byte[] bytes = file.getBytes();
        if (!magicOk(ext, bytes)) throw ApiException.invalid("file", "content does not match the file type ." + ext);
        scanner.scan(original, bytes);   // malware scanning hook (ClamAV adapter in the Standard profile)

        int version = 1;
        if (parentDocumentId != null) {
            Map<String, Object> parent = visible(parentDocumentId, p);
            version = ((Number) parent.get("version_no")).intValue() + 1;
            if (parent.get("parent_document_id") != null) parentDocumentId = (UUID) parent.get("parent_document_id");
        }
        UUID id = UUID.randomUUID();
        String key = "tenant/" + TenantContext.require() + "/" + Year.now() + "/" + id;
        store.put(key, bytes);
        jdbc.sql("""
            INSERT INTO documents.documents (id, tenant_id, name, category, content_type, size_bytes, sha256, storage_key, version_no, parent_document_id,
              visibility, owner_id, lead_id, account_id, contact_id, opportunity_id, ticket_id, created_by, updated_by)
            VALUES (:id, platform.current_tenant(), :n, :c, :ct, :sz, :h, :k, :v, :pd, :vis, :me, :l, :a, :co, :o, :tk, :me, :me)""")
            .param("id", id).param("n", name == null || name.isBlank() ? original : sanitize(name)).param("c", category)
            .param("ct", contentType(ext)).param("sz", (long) bytes.length).param("h", sha256(bytes)).param("k", key).param("v", version).param("pd", parentDocumentId)
            .param("vis", visibility).param("me", p.userId()).param("l", leadId).param("a", accountId).param("co", contactId).param("o", opportunityId).param("tk", ticketId).update();
        audit.record("document.uploaded", "document", id, Map.of("name", original, "size", bytes.length, "version", version));
        outbox.publish("document.uploaded", "document", id, Map.of("id", id));
        return ResponseEntity.status(201).body(view(visible(id, p)));
    }

    /** Attachments follow the ticket's access rules: the caller must be able to work on the ticket they attach to. */
    private void checkTicket(UUID ticketId, CrmPrincipal p) {
        p.need("ticket.write");
        long n = jdbc.sql("SELECT count(*) FROM support.tickets t WHERE t.id = :t AND status <> 'CLOSED' AND (CAST(:all AS boolean) OR t.assignee_id = :me OR t.created_by = :me OR t.assignee_id IS NULL)")
            .param("t", ticketId).param("all", p.has("ticket.all")).param("me", p.userId()).query(Long.class).single();
        if (n == 0) throw ApiException.notFound("Ticket");
    }

    @GetMapping
    @Transactional(readOnly = true)
    public Map<String, Object> list(@RequestParam(required = false) UUID accountId, @RequestParam(required = false) UUID contactId,
                                    @RequestParam(required = false) UUID opportunityId, @RequestParam(required = false) UUID leadId,
                                    @RequestParam(required = false) UUID ticketId, @RequestParam(required = false) String q, @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("document.read");
        size = Math.min(200, Math.max(1, size)); page = Math.max(0, page);
        String where = """
             WHERE d.status = 'ACTIVE' AND (CAST(:a AS uuid) IS NULL OR d.account_id = CAST(:a AS uuid)) AND (CAST(:c AS uuid) IS NULL OR d.contact_id = CAST(:c AS uuid))
               AND (CAST(:o AS uuid) IS NULL OR d.opportunity_id = CAST(:o AS uuid)) AND (CAST(:l AS uuid) IS NULL OR d.lead_id = CAST(:l AS uuid)) AND (CAST(:tk AS uuid) IS NULL OR d.ticket_id = CAST(:tk AS uuid))
               AND (CAST(:q AS text) IS NULL OR lower(d.name) LIKE CAST(:q AS text))""" + SCOPE;
        Map<String, Object> args = new HashMap<>();
        args.put("a", accountId); args.put("c", contactId); args.put("o", opportunityId); args.put("l", leadId); args.put("tk", ticketId);
        args.put("q", q == null || q.isBlank() ? null : "%" + q.toLowerCase().replace("%", "") + "%"); args.put("me", p.userId()); args.put("all", p.has("document.all"));
        long total = jdbc.sql("SELECT count(*) FROM documents.documents d " + where).params(args).query(Long.class).single();
        args.put("lim", size); args.put("off", (long) page * size);
        var rows = jdbc.sql("SELECT d.* FROM documents.documents d " + where + " ORDER BY d.created_at DESC LIMIT :lim OFFSET :off").params(args).query().listOfRows();
        return Rows.pageOf(rows.stream().map(DocumentController::view).toList(), page, size, total);
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public Map<String, Object> get(@PathVariable UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("document.read");
        return view(visible(id, p));
    }

    @GetMapping("/{id}/download")
    @Transactional
    public ResponseEntity<byte[]> download(@PathVariable UUID id) throws IOException {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("document.read");
        Map<String, Object> d = visible(id, p);
        byte[] bytes;
        try (var in = store.get((String) d.get("storage_key"))) { bytes = in.readAllBytes(); }
        audit.record("document.downloaded", "document", id, Map.of("name", String.valueOf(d.get("name"))));
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename((String) d.get("name"), StandardCharsets.UTF_8).build().toString())
            .header("X-Content-Type-Options", "nosniff")
            .contentType(MediaType.parseMediaType((String) d.get("content_type"))).contentLength(bytes.length).body(bytes);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public ResponseEntity<Void> archive(@PathVariable UUID id) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("document.write");
        Map<String, Object> d = visible(id, p);
        if (!p.userId().equals(d.get("owner_id")) && !p.has("document.all")) throw ApiException.forbidden("Only the owner can remove a document");
        jdbc.sql("UPDATE documents.documents SET status = 'ARCHIVED', updated_at = now(), updated_by = :u, version = version + 1 WHERE id = :id").param("u", p.userId()).param("id", id).update();
        audit.record("document.archived", "document", id, Map.of("name", String.valueOf(d.get("name"))));
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ helpers
    private Map<String, Object> visible(UUID id, CrmPrincipal p) {
        return jdbc.sql("SELECT d.* FROM documents.documents d WHERE d.id = :id AND d.status = 'ACTIVE'" + SCOPE)
            .param("id", id).param("me", p.userId()).param("all", p.has("document.all")).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.notFound("Document"));
    }
    private static Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> m = Rows.api(row);
        m.remove("tenantId"); m.remove("storageKey");   // internal storage location is never exposed
        return m;
    }
    private static String sanitize(String n) {
        if (n == null) return "file";
        String s = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        return s.isEmpty() ? "file" : s.length() > 200 ? s.substring(s.length() - 200) : s;
    }
    private static boolean magicOk(String ext, byte[] b) {
        return switch (ext) {
            case "pdf" -> starts(b, "%PDF");
            case "png" -> b.length > 4 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
            case "jpg", "jpeg" -> b.length > 3 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xD8;
            case "gif" -> starts(b, "GIF8");
            case "docx", "xlsx", "pptx" -> starts(b, "PK");
            case "doc", "xls", "ppt" -> b.length > 4 && (b[0] & 0xff) == 0xD0 && (b[1] & 0xff) == 0xCF;
            case "txt", "csv" -> { for (int i = 0; i < Math.min(b.length, 4096); i++) if (b[i] == 0) yield false; yield true; }
            default -> false;
        };
    }
    private static boolean starts(byte[] b, String s) {
        byte[] p = s.getBytes(StandardCharsets.US_ASCII);
        if (b.length < p.length) return false;
        for (int i = 0; i < p.length; i++) if (b[i] != p[i]) return false;
        return true;
    }
    private static String contentType(String ext) {
        return switch (ext) {
            case "pdf" -> "application/pdf"; case "png" -> "image/png"; case "jpg", "jpeg" -> "image/jpeg"; case "gif" -> "image/gif";
            case "txt" -> "text/plain"; case "csv" -> "text/csv";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "doc" -> "application/msword"; case "xls" -> "application/vnd.ms-excel"; case "ppt" -> "application/vnd.ms-powerpoint";
            default -> "application/octet-stream";
        };
    }
    private static String sha256(byte[] b) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
