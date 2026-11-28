package com.crmji.enterprise;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.CrudService;
import com.crmji.shared.EntityRegistry;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Document templates (SRS 16.3): {{customer.name}}-style placeholders and {{#if path}}...{{/if}} blocks. A placeholder is only ever looked up in a data
 * map that this class builds from records the caller may read; there is no expression language and no server-side code execution. Values are
 * HTML-escaped. Unknown placeholders are left visible and reported, never silently dropped.
 */
@Service
public class TemplateService {
    private static final Pattern IF = Pattern.compile("\\{\\{#if\\s+([a-zA-Z0-9_.]+)\\s*}}(.*?)\\{\\{/if}}", Pattern.DOTALL);
    private static final Pattern VAR = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_.]+)\\s*}}");

    private final JdbcClient jdbc;
    private final CrudService crud;
    private final EntityRegistry reg;
    private final AuditService audit;
    private final com.crmji.support.TicketService tickets;
    private final com.crmji.quotes.QuotationService quotes;

    public TemplateService(JdbcClient jdbc, CrudService crud, EntityRegistry reg, AuditService audit, com.crmji.support.TicketService tickets, com.crmji.quotes.QuotationService quotes) {
        this.jdbc = jdbc; this.crud = crud; this.reg = reg; this.audit = audit; this.tickets = tickets; this.quotes = quotes;
    }

    @Transactional
    public Map<String, Object> render(UUID templateId, UUID recordId) {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("template.read");
        Map<String, Object> t = crud.get(reg.require("document-templates"), templateId);
        Map<String, Object> data = new LinkedHashMap<>();
        String type = (String) t.get("entityType");
        if (recordId != null) {
            if (type == null) throw ApiException.invalid("recordId", "this template is not tied to a record type");
            data = context(type, recordId, p);
        }
        data.put("today", java.time.LocalDate.now().toString());
        data.put("salesperson", Map.of("name", p.name() == null ? "" : p.name(), "email", p.email() == null ? "" : p.email()));
        Set<String> missing = new LinkedHashSet<>();
        String out = substitute(String.valueOf(t.get("body")), data, missing);
        return Map.of("templateId", templateId, "html", out, "unresolved", missing);
    }

    String substitute(String body, Map<String, Object> data, Set<String> missing) {
        Matcher m = IF.matcher(body);
        StringBuilder sb = new StringBuilder();
        while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(truthy(lookup(data, m.group(1))) ? m.group(2) : ""));
        m.appendTail(sb);
        Matcher v = VAR.matcher(sb.toString());
        StringBuilder out = new StringBuilder();
        while (v.find()) {
            Object val = lookup(data, v.group(1));
            if (val == null) { missing.add(v.group(1)); v.appendReplacement(out, Matcher.quoteReplacement(v.group())); }
            else v.appendReplacement(out, Matcher.quoteReplacement(escape(val.toString())));
        }
        v.appendTail(out);
        return out.toString();
    }
    private static boolean truthy(Object v) { return v != null && !v.toString().isBlank() && !v.toString().equals("false") && !v.toString().equals("0"); }
    private static Object lookup(Map<String, Object> data, String path) {
        Object cur = data;
        for (String part : path.split("\\.")) { if (!(cur instanceof Map<?, ?> m)) return null; cur = m.get(part); }
        return cur instanceof Map ? null : cur;
    }
    private static String escape(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }

    /** Data for one record plus its account / contact / owner; every record is loaded through the same visibility rules as its own API. */
    private Map<String, Object> context(String type, UUID id, CrmPrincipal p) {
        Map<String, Object> rec = switch (type) {
            case "lead" -> crud.get(reg.require("leads"), id);
            case "account" -> crud.get(reg.require("accounts"), id);
            case "contact" -> crud.get(reg.require("contacts"), id);
            case "opportunity" -> crud.get(reg.require("opportunities"), id);
            case "contract" -> crud.get(reg.require("contracts"), id);
            case "order" -> crud.get(reg.require("sales-orders"), id);
            case "ticket" -> tickets.get(id);
            case "quotation" -> quotes.get(id);
            default -> throw ApiException.invalid("entityType", "is not supported");
        };
        Map<String, Object> data = new LinkedHashMap<>();
        Map<String, Object> flat = new LinkedHashMap<>();
        rec.forEach((k, v) -> { if (v != null && !(v instanceof Map) && !(v instanceof Iterable)) { flat.put(k, v); flat.put(com.crmji.shared.Rows.snake(k), v); } });
        data.put(type, flat);
        UUID accountId = flat.get("accountId") == null ? ("account".equals(type) ? id : null) : UUID.fromString(flat.get("accountId").toString());
        UUID contactId = flat.get("contactId") == null ? ("contact".equals(type) ? id : (flat.get("primaryContactId") == null ? null : UUID.fromString(flat.get("primaryContactId").toString()))) : UUID.fromString(flat.get("contactId").toString());
        Map<String, Object> customer = new LinkedHashMap<>();
        if (accountId != null && p.has("account.read")) {
            try { Map<String, Object> a = crud.get(reg.require("accounts"), accountId); customer.put("company", a.get("name")); customer.put("name", a.get("name")); customer.put("email", a.get("email")); customer.put("phone", a.get("phone")); customer.put("city", a.get("city")); }
            catch (ApiException ignored) { /* an account the caller may not see contributes nothing */ }
        }
        if (contactId != null && p.has("contact.read")) {
            try { Map<String, Object> c = crud.get(reg.require("contacts"), contactId); customer.put("name", ((c.get("firstName") == null ? "" : c.get("firstName") + " ") + c.get("lastName")).trim()); customer.put("email", c.get("email")); customer.put("phone", c.get("phone")); }
            catch (ApiException ignored) { }
        }
        if ("lead".equals(type)) { customer.put("name", flat.get("name")); customer.put("company", flat.get("company")); customer.put("email", flat.get("email")); customer.put("phone", flat.get("phone")); }
        customer.values().removeIf(java.util.Objects::isNull);
        data.put("customer", customer);
        audit.record("template.rendered", type, id, Map.of());
        return data;
    }
}
