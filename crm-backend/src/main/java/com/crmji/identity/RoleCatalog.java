package com.crmji.identity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Default roles created for every tenant. Administrators can add custom roles and adjust these (except ADMIN). */
public final class RoleCatalog {
    private RoleCatalog() {}

    public record RoleDef(String code, String name, String description, List<String> permissions) {}

    private static List<String> res(String r, String... acts) {
        return java.util.Arrays.stream(acts).map(a -> r + "." + a).toList();
    }
    @SafeVarargs private static List<String> join(List<String>... l) {
        return java.util.Arrays.stream(l).flatMap(List::stream).toList();
    }

    public static final List<String> ALL = List.of(
        "tenant.admin", "user.read", "user.write",
        "lead.read", "lead.write", "lead.delete", "lead.all",
        "account.read", "account.write", "account.delete", "account.all",
        "contact.read", "contact.write", "contact.delete", "contact.all",
        "opportunity.read", "opportunity.write", "opportunity.delete", "opportunity.all", "pipeline.write",
        "activity.read", "activity.write", "activity.delete", "activity.all",
        "document.read", "document.write", "document.all", "audit.read", "report.read",
        "product.read", "product.write", "product.delete", "quote.read", "quote.write", "quote.delete", "quote.all", "quote.approve", "approval.configure",
        "ticket.read", "ticket.write", "ticket.delete", "ticket.all", "support.configure",
        "campaign.read", "campaign.write", "campaign.delete", "campaign.send",
        "ai.use", "ai.admin", "knowledge.read", "knowledge.write", "knowledge.delete", "knowledge.approve",
        "order.read", "order.write", "order.all", "contract.read", "contract.write", "contract.all", "target.read", "target.write", "territory.read", "territory.write",
        "partner.read", "partner.write", "subscription.read", "subscription.write", "subscription.all", "calendar.read", "calendar.write", "calendar.all",
        "visit.read", "visit.write", "visit.all", "chat.use", "chat.admin", "automation.read", "automation.write", "template.read", "template.write", "report.write", "customfield.write",
        "integration.manage", "portal.manage", "channel.read", "channel.send");

    public static final Map<String, RoleDef> DEFAULTS = new LinkedHashMap<>();
    static {
        add("ADMIN", "Tenant administrator", "Full access to the tenant, users, settings and audit trail", ALL);
        add("SALES_MANAGER", "Sales manager", "Pipeline oversight, lead assignment and team visibility",
            join(res("lead", "read", "write", "delete", "all"), res("account", "read", "write", "delete", "all"),
                 res("contact", "read", "write", "delete", "all"), res("opportunity", "read", "write", "delete", "all"),
                 List.of("pipeline.write"), res("activity", "read", "write", "delete", "all"),
                 res("document", "read", "write", "all"), List.of("report.read", "user.read"),
                 res("product", "read", "write"), res("quote", "read", "write", "delete", "all", "approve"), res("ticket", "read"), res("campaign", "read"), List.of("ai.use", "knowledge.read")));
        add("SALES_EXEC", "Sales executive", "Works own leads, accounts, contacts, opportunities and tasks",
            join(res("lead", "read", "write"), res("account", "read", "write"), res("contact", "read", "write"),
                 res("opportunity", "read", "write"), res("activity", "read", "write"), res("document", "read", "write"),
                 List.of("report.read"), res("product", "read"), res("quote", "read", "write"), res("ticket", "read"), List.of("ai.use", "knowledge.read")));
        add("MARKETING", "Marketing user", "Lead capture and qualification across the tenant",
            join(res("lead", "read", "write", "all"), res("account", "read"), res("contact", "read", "write"),
                 res("activity", "read", "write"), res("document", "read"), List.of("report.read"), res("campaign", "read", "write", "delete", "send"), List.of("ai.use", "knowledge.read")));
        add("SUPPORT_AGENT", "Support agent", "Customer-facing read access and own tasks",
            join(res("account", "read"), res("contact", "read"), res("activity", "read", "write"), res("document", "read"),
                 res("ticket", "read", "write"), res("product", "read"), List.of("ai.use", "knowledge.read", "knowledge.write")));
        add("SUPPORT_MANAGER", "Support manager", "Customer visibility and team activity oversight",
            join(res("account", "read", "all"), res("contact", "read", "all"), res("activity", "read", "write", "delete", "all"),
                 res("document", "read"), List.of("report.read", "user.read"),
                 res("ticket", "read", "write", "delete", "all"), List.of("support.configure"), res("product", "read"), List.of("ai.use", "knowledge.read", "knowledge.write", "knowledge.delete", "knowledge.approve")));
        add("ANALYST", "Analyst / management", "Read-only visibility across the tenant plus reports",
            join(res("lead", "read", "all"), res("account", "read", "all"), res("contact", "read", "all"),
                 res("opportunity", "read", "all"), res("activity", "read", "all"), res("document", "read"),
                 List.of("report.read"), res("product", "read"), res("quote", "read", "all"), res("ticket", "read", "all"), res("campaign", "read"), List.of("ai.use", "knowledge.read")));
    }
    /** Enterprise-module permissions per default role (V9); ADMIN already receives ALL. Mirrors the grants in V9__enterprise_modules.sql. */
    private static final Map<String, List<String>> V9 = Map.of(
        "SALES_MANAGER", List.of("order.read", "order.write", "order.all", "contract.read", "contract.write", "contract.all", "target.read", "target.write", "territory.read", "territory.write",
            "partner.read", "partner.write", "subscription.read", "subscription.write", "subscription.all", "calendar.read", "calendar.write", "calendar.all",
            "visit.read", "visit.write", "visit.all", "chat.use", "automation.read", "template.read", "template.write", "report.write"),
        "SALES_EXEC", List.of("order.read", "order.write", "contract.read", "contract.write", "target.read", "territory.read", "partner.read", "subscription.read", "subscription.write",
            "calendar.read", "calendar.write", "visit.read", "visit.write", "chat.use", "template.read"),
        "MARKETING", List.of("territory.read", "calendar.read", "calendar.write", "chat.use", "template.read", "template.write"),
        "SUPPORT_AGENT", List.of("calendar.read", "calendar.write", "chat.use", "template.read"),
        "SUPPORT_MANAGER", List.of("calendar.read", "calendar.write", "calendar.all", "chat.use", "template.read", "template.write", "automation.read"),
        "ANALYST", List.of("order.read", "order.all", "contract.read", "contract.all", "target.read", "territory.read", "partner.read", "subscription.read", "subscription.all",
            "calendar.read", "visit.read", "visit.all", "chat.use", "template.read", "report.write"));
    /** V10 permissions per default role; mirrors V10__integrations_portal_security.sql. */
    private static final Map<String, List<String>> V10 = Map.of(
        "SALES_MANAGER", List.of("portal.manage", "channel.read", "channel.send"), "SALES_EXEC", List.of("channel.read", "channel.send"),
        "SUPPORT_MANAGER", List.of("portal.manage", "channel.read", "channel.send"), "SUPPORT_AGENT", List.of("channel.read", "channel.send"));
    static {
        V10.forEach((code, extra) -> { RoleDef d = DEFAULTS.get(code); DEFAULTS.put(code, new RoleDef(d.code(), d.name(), d.description(), join(d.permissions(), extra))); });
    }
    static {
        V9.forEach((code, extra) -> { RoleDef d = DEFAULTS.get(code); DEFAULTS.put(code, new RoleDef(d.code(), d.name(), d.description(), join(d.permissions(), extra))); });
    }
    private static void add(String code, String name, String desc, List<String> perms) { DEFAULTS.put(code, new RoleDef(code, name, desc, perms)); }
}
