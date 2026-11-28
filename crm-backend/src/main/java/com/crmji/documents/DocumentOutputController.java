package com.crmji.documents;

import com.crmji.enterprise.EnterpriseService;
import com.crmji.enterprise.TemplateService;
import com.crmji.quotes.QuotationService;
import com.crmji.shared.ApiException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** PDF output and signature evidence for staff. Visibility is whatever the underlying module allows the caller to read. */
@RestController
@org.springframework.web.bind.annotation.RequestMapping("/api/v1")
public class DocumentOutputController {
    public record TemplatePdf(UUID recordId) {}
    private final EnterpriseService enterprise;
    private final QuotationService quotes;
    private final TemplateService templates;
    private final PdfService pdf;
    private final SignatureService signatures;
    private final JdbcClient jdbc;

    public DocumentOutputController(EnterpriseService enterprise, QuotationService quotes, TemplateService templates, PdfService pdf, SignatureService signatures, JdbcClient jdbc) {
        this.enterprise = enterprise; this.quotes = quotes; this.templates = templates; this.pdf = pdf; this.signatures = signatures; this.jdbc = jdbc;
    }

    @GetMapping("/quotations/{id}/pdf")
    @Transactional(readOnly = true)
    public ResponseEntity<byte[]> quotation(@PathVariable UUID id) {
        Map<String, Object> q = quotes.get(id);
        return pdfResponse(pdf.quotation(q, accountName(q.get("accountId"))), "quotation-" + q.get("number"));
    }

    @GetMapping("/sales-orders/{id}/pdf")
    @Transactional(readOnly = true)
    public ResponseEntity<byte[]> order(@PathVariable UUID id) {
        Map<String, Object> o = enterprise.read("sales-orders", id);
        return pdfResponse(pdf.order(o, accountName(o.get("accountId"))), "order-" + o.get("number"));
    }

    @GetMapping("/contracts/{id}/pdf")
    @Transactional(readOnly = true)
    public ResponseEntity<byte[]> contract(@PathVariable UUID id) {
        Map<String, Object> c = enterprise.read("contracts", id);
        Map<String, Object> row = enterprise.contractRow(id);
        String hash = SignatureService.hash(SignatureService.contractText(row));
        List<Map<String, Object>> sigs = signatures.raw("contract", id);
        boolean unchanged = sigs.stream().allMatch(s -> hash.equals(s.get("document_hash")));
        return pdfResponse(pdf.contract(c, accountName(c.get("accountId")), PdfService.sigs(sigs), unchanged), "contract-" + c.get("number"));
    }

    /** Who signed, when, from where, and whether the contract still reads exactly as it did at signing. */
    @GetMapping("/contracts/{id}/signatures")
    @Transactional(readOnly = true)
    public Map<String, Object> contractSignatures(@PathVariable UUID id) {
        Map<String, Object> row = enterprise.contractRow(id);
        String hash = SignatureService.hash(SignatureService.contractText(row));
        return Map.of("currentHash", hash, "signatures", signatures.verify("contract", id, hash));
    }

    @PostMapping("/document-templates/{id}/pdf")
    @Transactional
    public ResponseEntity<byte[]> template(@PathVariable UUID id, @RequestBody(required = false) TemplatePdf in) {
        Map<String, Object> r = templates.render(id, in == null ? null : in.recordId());
        return pdfResponse(pdf.fromHtml("Document", String.valueOf(r.get("html"))), "document");
    }

    private String accountName(Object id) {
        if (id == null) throw ApiException.notFound("Account");
        return jdbc.sql("SELECT name FROM sales.accounts WHERE id = :id").param("id", UUID.fromString(id.toString())).query(String.class).optional().orElse("");
    }

    static ResponseEntity<byte[]> pdfResponse(byte[] bytes, String name) {
        String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + safe + ".pdf\"").header("X-Content-Type-Options", "nosniff").body(bytes);
    }
}
