package com.crmji.documents;

import com.lowagie.text.Document;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.Image;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Printable quotations, contracts, orders and templates. Rendering is deterministic text layout (no HTML engine, no remote resources, so a template cannot make the
 * server fetch anything). Built-in Helvetica covers Western European text; other scripts are replaced by '?' rather than silently dropped.
 */
@Service
public class PdfService {
    private static final Font H1 = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 18);
    private static final Font H2 = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 11);
    private static final Font BODY = FontFactory.getFont(FontFactory.HELVETICA, 10);
    private static final Font SMALL = FontFactory.getFont(FontFactory.HELVETICA, 8, java.awt.Color.GRAY);
    private final JdbcClient jdbc;
    public PdfService(JdbcClient jdbc) { this.jdbc = jdbc; }

    public record Sig(String name, String kind, String signedAt, String hash, String image, String ip) {}

    public static List<Sig> sigs(List<Map<String, Object>> rows) {
        return rows.stream().map(r -> new Sig(String.valueOf(r.get("signer_name")), String.valueOf(r.get("signer_kind")), String.valueOf(r.get("signed_at")),
            String.valueOf(r.get("document_hash")), (String) r.get("signature_image"), (String) r.get("source_ip"))).toList();
    }

    private interface Body { void write(Document d) throws Exception; }
    private byte[] build(String title, String number, Body body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document d = new Document(PageSize.A4, 40, 40, 50, 50);
        try {
            PdfWriter.getInstance(d, out);
            d.addTitle(t(title));
            d.addCreator("CRM-Ji");
            d.open();
            String org = jdbc.sql("SELECT name FROM platform.tenants").query(String.class).optional().orElse("");
            d.add(new Paragraph(t(org), SMALL));
            d.add(new Paragraph(t(title) + (number == null ? "" : "  " + t(number)), H1));
            d.add(new Paragraph(" "));
            body.write(d);
            d.close();
        } catch (Exception e) { throw new IllegalStateException("PDF could not be built", e); }
        return out.toByteArray();
    }

    public byte[] quotation(Map<String, Object> q, String accountName) {
        return build("Quotation", s(q.get("number")), d -> {
            d.add(kv("Name", q.get("name")));
            d.add(kv("Customer", accountName));
            d.add(kv("Status", q.get("status")));
            d.add(kv("Valid until", q.get("validUntil")));
            d.add(new Paragraph(" "));
            PdfPTable t = new PdfPTable(new float[] {5, 1.3f, 2, 1.3f, 1.3f, 2});
            t.setWidthPercentage(100);
            for (String h : new String[] {"Description", "Qty", "Unit price", "Disc %", "Tax %", "Total"}) head(t, h);
            @SuppressWarnings("unchecked") List<Map<String, Object>> lines = (List<Map<String, Object>>) q.getOrDefault("lines", List.of());
            for (Map<String, Object> l : lines) {
                cell(t, l.get("description"), Element.ALIGN_LEFT); cell(t, l.get("quantity"), Element.ALIGN_RIGHT); cell(t, l.get("unitPrice"), Element.ALIGN_RIGHT);
                cell(t, l.get("discountPct"), Element.ALIGN_RIGHT); cell(t, l.get("taxRate"), Element.ALIGN_RIGHT); cell(t, l.get("lineTotal"), Element.ALIGN_RIGHT);
            }
            d.add(t);
            d.add(new Paragraph(" "));
            String cur = s(q.get("currency"));
            d.add(right("Subtotal: " + q.get("subtotal") + " " + cur)); d.add(right("Discount: " + q.get("discountTotal") + " " + cur));
            d.add(right("Tax: " + q.get("taxTotal") + " " + cur)); d.add(new Paragraph(t("Total: " + q.get("total") + " " + cur), H2));
            if (q.get("terms") != null) { d.add(new Paragraph(" ")); d.add(new Paragraph("Terms", H2)); d.add(new Paragraph(t(s(q.get("terms"))), BODY)); }
        });
    }

    public byte[] contract(Map<String, Object> c, String accountName, List<Sig> signatures, boolean documentUnchanged) {
        return build("Contract", s(c.get("number")), d -> {
            d.add(kv("Title", c.get("title")));
            d.add(kv("Customer", accountName));
            d.add(kv("Version", c.get("contractVersion")));
            d.add(kv("Status", c.get("status")));
            d.add(kv("Period", s(c.get("startDate")) + " to " + s(c.get("endDate"))));
            d.add(kv("Value", c.get("value") == null ? null : c.get("value") + " " + s(c.get("currency"))));
            d.add(new Paragraph(" "));
            d.add(new Paragraph("Terms", H2));
            d.add(new Paragraph(t(s(c.get("terms"))), BODY));
            signatureBlock(d, signatures, documentUnchanged);
        });
    }

    public byte[] order(Map<String, Object> o, String accountName) {
        return build("Sales order", s(o.get("number")), d -> {
            d.add(kv("Customer", accountName));
            d.add(kv("Status", o.get("status")));
            d.add(kv("Order date", o.get("orderDate")));
            d.add(kv("Delivery", o.get("deliveryStatus")));
            d.add(kv("Total", o.get("total") + " " + s(o.get("currency"))));
            if (o.get("notes") != null) { d.add(new Paragraph(" ")); d.add(new Paragraph(t(s(o.get("notes"))), BODY)); }
        });
    }

    /** A rendered template (HTML with escaped values) as plain paragraphs. */
    public byte[] fromHtml(String title, String html) {
        String text = html.replaceAll("(?i)<br\\s*/?>|</p>|</div>|</h[1-6]>|</li>", "\n").replaceAll("<[^>]*>", "")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&");
        return build(title, null, d -> { for (String para : text.split("\n")) d.add(new Paragraph(t(para.isBlank() ? " " : para.trim()), BODY)); });
    }

    private void signatureBlock(Document d, List<Sig> sigs, boolean unchanged) throws Exception {
        d.add(new Paragraph(" "));
        d.add(new Paragraph("Signatures", H2));
        if (sigs.isEmpty()) { d.add(new Paragraph("Not signed yet.", BODY)); return; }
        for (Sig s : sigs) {
            d.add(new Paragraph(t(s.name()) + "  (" + s.kind().toLowerCase() + ")  " + s.signedAt(), BODY));
            if (s.image() != null) {
                Image img = Image.getInstance(Base64.getDecoder().decode(s.image().substring(s.image().indexOf(',') + 1)));
                img.scaleToFit(200, 80);
                d.add(img);
            }
            d.add(new Paragraph("Document fingerprint (SHA-256): " + s.hash() + (s.ip() == null ? "" : "   from " + s.ip()), SMALL));
        }
        d.add(new Paragraph(unchanged ? "The document is unchanged since it was signed." : "WARNING: the document has changed since it was signed.", unchanged ? SMALL : H2));
    }

    // ---- small layout helpers
    private static Paragraph kv(String k, Object v) {
        Paragraph p = new Paragraph();
        p.add(new Phrase(k + ": ", H2));
        p.add(new Phrase(t(v == null ? "-" : v.toString()), BODY));
        return p;
    }
    private static Paragraph right(String text) { Paragraph p = new Paragraph(t(text), BODY); p.setAlignment(Element.ALIGN_RIGHT); return p; }
    private static void head(PdfPTable t, String h) {
        PdfPCell c = new PdfPCell(new Phrase(h, H2)); c.setBackgroundColor(new java.awt.Color(230, 230, 230)); c.setPadding(4); t.addCell(c);
    }
    private static void cell(PdfPTable t, Object v, int align) {
        PdfPCell c = new PdfPCell(new Phrase(t(v == null ? "" : v.toString()), BODY)); c.setHorizontalAlignment(align); c.setPadding(4); c.setBorder(Rectangle.BOTTOM); t.addCell(c);
    }
    private static String s(Object o) { return o == null ? "" : o.toString(); }
    /** Replace anything outside Latin-1 (what built-in Helvetica can draw) with '?'. */
    private static String t(String in) {
        StringBuilder sb = new StringBuilder(in.length());
        for (char c : in.toCharArray()) sb.append(c == '\n' || c == '\t' || (c >= 32 && c < 127) || (c >= 160 && c <= 255) ? c : '?');
        return sb.toString();
    }
}
