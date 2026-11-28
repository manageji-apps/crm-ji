package com.crmji.enterprise;

import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import com.crmji.shared.TenantContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Read-only calendar subscription (iCalendar). A user creates a private link and adds it to Google Calendar, Outlook or Apple Calendar, which then poll it.
 * This is one-way (CRM to calendar) and the link is a secret: anyone holding it can read that user's events, so it can be regenerated, which kills the old one.
 * The window is 14 days back to 85 days ahead.
 */
@Service
public class CalendarFeedService {
    private static final SecureRandom RNG = new SecureRandom();
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private final JdbcClient jdbc;
    private final InsightService insight;
    private final TransactionTemplate tx;
    public CalendarFeedService(JdbcClient jdbc, InsightService insight, TransactionTemplate tx) { this.jdbc = jdbc; this.insight = insight; this.tx = tx; }

    /** Creates or replaces the caller's feed token and returns the path to subscribe to (shown once). */
    public Map<String, Object> regenerate() {
        CrmPrincipal p = CrmPrincipal.require();
        p.need("calendar.read");
        byte[] b = new byte[32]; RNG.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        tx.executeWithoutResult(s -> jdbc.sql("""
            INSERT INTO sales.calendar_feeds (tenant_id, user_id, token_hash) VALUES (platform.current_tenant(), :u, :h)
            ON CONFLICT (tenant_id, user_id) DO UPDATE SET token_hash = :h, created_at = now()""").param("u", p.userId()).param("h", hash(token)).update());
        return Map.of("path", "/api/v1/public/calendar/" + token + ".ics");
    }
    public boolean exists() {
        CrmPrincipal p = CrmPrincipal.require();
        return jdbc.sql("SELECT count(*) FROM sales.calendar_feeds WHERE user_id = :u").param("u", p.userId()).query(Integer.class).single() > 0;
    }

    /** Unauthenticated entry: the token alone identifies tenant and user. Unknown token is a plain 404. */
    public String ics(String token) {
        List<Map<String, Object>> who = jdbc.sql("SELECT * FROM sales.resolve_calendar_feed(:h)").param("h", hash(token)).query().listOfRows();
        if (who.isEmpty()) throw ApiException.notFound("Calendar");
        UUID tenant = (UUID) who.get(0).get("tenant_id"), user = (UUID) who.get(0).get("user_id");
        TenantContext.set(tenant);
        try {
            Map<String, Object> u = jdbc.sql("SELECT email, full_name FROM identity.users WHERE id = :id").param("id", user).query().singleRow();
            Set<String> perms = jdbc.sql("SELECT DISTINCT rp.permission_code FROM identity.user_roles ur JOIN identity.role_permissions rp ON rp.role_id = ur.role_id WHERE ur.user_id = :u")
                .param("u", user).query(String.class).set();
            if (!perms.contains("calendar.read")) throw ApiException.notFound("Calendar");
            CrmPrincipal p = new CrmPrincipal(user, tenant, null, (String) u.get("email"), (String) u.get("full_name"), perms);
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, List.of()));
            Instant now = Instant.now();
            List<Map<String, Object>> events = insight.calendar(now.minusSeconds(14 * 86400L).toString(), now.plusSeconds(85 * 86400L).toString());
            return render((String) u.get("full_name"), events);
        } finally { SecurityContextHolder.clearContext(); TenantContext.clear(); }
    }

    static String render(String owner, List<Map<String, Object>> events) {
        StringBuilder sb = new StringBuilder();
        line(sb, "BEGIN:VCALENDAR"); line(sb, "VERSION:2.0"); line(sb, "PRODID:-//CRM-Ji//Calendar//EN"); line(sb, "CALSCALE:GREGORIAN");
        line(sb, "X-WR-CALNAME:" + esc("CRM-Ji - " + owner));
        String stamp = UTC.format(Instant.now());
        for (Map<String, Object> e : events) {
            Instant s = inst(e.get("startsAt")), en = inst(e.get("endsAt"));
            line(sb, "BEGIN:VEVENT");
            line(sb, "UID:" + e.get("id") + (e.get("occurrence") == null ? "" : "-" + e.get("occurrence")) + "@crm-ji");
            line(sb, "DTSTAMP:" + stamp);
            if (Boolean.TRUE.equals(e.get("allDay"))) { line(sb, "DTSTART;VALUE=DATE:" + DAY.format(s)); line(sb, "DTEND;VALUE=DATE:" + DAY.format(en.plusSeconds(86400))); }
            else { line(sb, "DTSTART:" + UTC.format(s)); line(sb, "DTEND:" + UTC.format(en)); }
            line(sb, "SUMMARY:" + esc(String.valueOf(e.get("title"))));
            if (e.get("location") != null) line(sb, "LOCATION:" + esc(String.valueOf(e.get("location"))));
            StringBuilder d = new StringBuilder();
            if (e.get("meetingUrl") != null) d.append("Join: ").append(e.get("meetingUrl"));
            if (e.get("minutes") != null) d.append(d.length() > 0 ? "\n" : "").append(e.get("minutes"));
            if (d.length() > 0) line(sb, "DESCRIPTION:" + esc(d.toString()));
            if ("COMPLETED".equals(e.get("status"))) line(sb, "STATUS:CONFIRMED");
            line(sb, "END:VEVENT");
        }
        line(sb, "END:VCALENDAR");
        return sb.toString();
    }
    private static Instant inst(Object v) { return v instanceof Instant i ? i : v instanceof java.sql.Timestamp t ? t.toInstant() : OffsetDateTime.parse(v.toString()).toInstant(); }
    /** RFC 5545 text escaping; this also removes any way for event text to inject extra properties with a line break. */
    static String esc(String s) { return s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n"); }
    /** Lines are folded at 75 octets with CRLF + space, as the format requires. */
    private static void line(StringBuilder out, String l) {
        byte[] b = l.getBytes(StandardCharsets.UTF_8);
        if (b.length <= 75) { out.append(l).append("\r\n"); return; }
        StringBuilder cur = new StringBuilder();
        int bytes = 0, limit = 75;
        for (int i = 0; i < l.length(); ) {
            int cp = l.codePointAt(i);
            String ch = new String(Character.toChars(cp));
            int n = ch.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + n > limit) { out.append(cur).append("\r\n "); cur.setLength(0); bytes = 0; limit = 74; }
            cur.append(ch); bytes += n; i += Character.charCount(cp);
        }
        out.append(cur).append("\r\n");
    }
    private static String hash(String t) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(t.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
