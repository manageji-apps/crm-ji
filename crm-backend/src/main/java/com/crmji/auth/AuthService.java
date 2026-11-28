package com.crmji.auth;

import com.crmji.audit.AuditService;
import com.crmji.security.AuthProperties;
import com.crmji.shared.ApiException;
import com.crmji.shared.TenantContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Built-in identity provider for the Essential profile. In the Standard profile (crm.auth.mode=oidc) Keycloak issues
 * the tokens and this service is only used for tenant registration and invitations.
 * Password hashes live in the separate "idp" schema, never in CRM business tables.
 */
@Service
public class AuthService {
    private static final SecureRandom RNG = new SecureRandom();
    private static final int MAX_FAILED = 5;
    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final JwtEncoder jwt;
    private final AuthProperties props;
    private final ProvisioningService provisioning;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final String dummyHash;
    private final MfaService mfa;

    public AuthService(JdbcClient jdbc, PasswordEncoder encoder, JwtEncoder jwt, AuthProperties props,
                       ProvisioningService provisioning, AuditService audit, TransactionTemplate tx, MfaService mfa) {
        this.mfa = mfa;
        this.jdbc = jdbc; this.encoder = encoder; this.jwt = jwt; this.props = props; this.provisioning = provisioning;
        this.audit = audit; this.tx = tx; this.dummyHash = encoder.encode("not-a-real-password");
    }

    // ------------------------------------------------------------------ registration
    public Map<String, Object> registerTenant(String orgName, String slug, String adminName, String email, String password) {
        checkPassword(password);
        String s = slug == null || slug.isBlank() ? slugify(orgName) + "-" + HexFormat.of().formatHex(randomBytes(2)) : slug.toLowerCase();
        if (!s.matches("^[a-z0-9][a-z0-9-]{1,38}[a-z0-9]$")) throw ApiException.invalid("slug", "Use 3-40 lowercase letters, digits or hyphens");
        UUID tenantId = UUID.randomUUID(), subject = UUID.randomUUID();
        try {
            ProvisioningService.Result r = TenantContext.call(tenantId, () -> tx.execute(st -> {
                jdbc.sql("INSERT INTO idp.accounts (id, email, password_hash) VALUES (:id, :e, :p)")
                    .param("id", subject).param("e", email.trim()).param("p", encoder.encode(password)).update();
                return provisioning.provision(tenantId, orgName.trim(), s, subject, email.trim(), adminName.trim());
            }));
            Map<String, Object> out = new LinkedHashMap<>(tokens(subject));
            out.put("tenantId", r.tenantId()); out.put("slug", s); out.put("userId", r.userId());
            return out;
        } catch (DuplicateKeyException e) {
            String m = String.valueOf(e.getMostSpecificCause().getMessage());
            throw ApiException.conflict("DUPLICATE", m.contains("idp_accounts_email") ? "This email is already registered" : "Organization identifier is already taken");
        }
    }

    // ------------------------------------------------------------------ login / refresh / logout
    public Map<String, Object> login(String email, String password) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM idp.accounts WHERE lower(email) = lower(:e)").param("e", email.trim()).query().listOfRows();
        if (rows.isEmpty()) { encoder.matches(password, dummyHash); throw invalid(); }   // equalise timing, no user enumeration
        Map<String, Object> a = rows.get(0);
        UUID id = (UUID) a.get("id");
        java.sql.Timestamp lock = (java.sql.Timestamp) a.get("locked_until");
        if (lock != null && lock.toInstant().isAfter(Instant.now()))
            throw new ApiException(429, "ACCOUNT_LOCKED", "Too many failed attempts. Try again later.");
        String hash = (String) a.get("password_hash");
        boolean ok = "ACTIVE".equals(a.get("status")) && hash != null && encoder.matches(password, hash);
        UUID[] who = membership(id);
        if (!ok) {
            jdbc.sql("""
                UPDATE idp.accounts SET
                  locked_until = CASE WHEN failed_attempts + 1 >= :m THEN now() + interval '15 minutes' ELSE locked_until END,
                  failed_attempts = CASE WHEN failed_attempts + 1 >= :m THEN 0 ELSE failed_attempts + 1 END
                WHERE id = :id""").param("m", MAX_FAILED).param("id", id).update();
            audit.write(who[0], who[1], email, "LOGIN_FAILED", "user", who[1], "DENIED", null, null, null);
            throw invalid();
        }
        jdbc.sql("UPDATE idp.accounts SET failed_attempts = 0, locked_until = NULL, last_login_at = now() WHERE id = :id").param("id", id).update();
        if (mfa.enabled(id)) {   // password was right, but a second factor is required before any token exists
            String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
            jdbc.sql("DELETE FROM idp.mfa_challenges WHERE expires_at < now()").update();
            jdbc.sql("INSERT INTO idp.mfa_challenges (token_hash, account_id, expires_at) VALUES (:h, :a, now() + interval '5 minutes')").param("h", sha256(challenge)).param("a", id).update();
            audit.write(who[0], who[1], email, "LOGIN_MFA_REQUIRED", "user", who[1], "SUCCESS", null, null, null);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("mfaRequired", true); m.put("challengeToken", challenge); m.put("expiresIn", 300);
            return m;
        }
        audit.write(who[0], who[1], email, "LOGIN_SUCCESS", "user", who[1], "SUCCESS", null, null, null);
        return tokens(id);
    }

    /** Second step of a login: the challenge from {@link #login} plus an authenticator or recovery code. Five wrong codes destroy the challenge. */
    public Map<String, Object> verifyMfa(String challenge, String code) {
        String h = sha256(challenge == null ? "" : challenge);
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM idp.mfa_challenges WHERE token_hash = :h AND expires_at > now()").param("h", h).query().listOfRows();
        if (rows.isEmpty()) throw new ApiException(401, "INVALID_CHALLENGE", "The sign-in has expired. Enter your password again.");
        UUID account = (UUID) rows.get(0).get("account_id");
        UUID[] who = membership(account);
        if (!mfa.checkCode(account, code)) {
            int attempts = jdbc.sql("UPDATE idp.mfa_challenges SET attempts = attempts + 1 WHERE token_hash = :h RETURNING attempts").param("h", h).query(Integer.class).single();
            if (attempts >= 5) jdbc.sql("DELETE FROM idp.mfa_challenges WHERE token_hash = :h").param("h", h).update();
            audit.write(who[0], who[1], null, "LOGIN_MFA_FAILED", "user", who[1], "DENIED", null, null, null);
            throw new ApiException(401, "INVALID_CODE", "That code is not right");
        }
        jdbc.sql("DELETE FROM idp.mfa_challenges WHERE token_hash = :h").param("h", h).update();
        jdbc.sql("UPDATE idp.accounts SET last_login_at = now() WHERE id = :id").param("id", account).update();
        audit.write(who[0], who[1], null, "LOGIN_SUCCESS", "user", who[1], "SUCCESS", null, null, Map.of("mfa", true));
        return tokens(account);
    }

    public Map<String, Object> refresh(String refreshToken) {
        String h = sha256(refreshToken);
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM idp.refresh_tokens WHERE token_hash = :h").param("h", h).query().listOfRows();
        if (rows.isEmpty()) throw new ApiException(401, "INVALID_REFRESH", "Invalid refresh token");
        Map<String, Object> t = rows.get(0);
        UUID account = (UUID) t.get("account_id");
        if ((Boolean) t.get("revoked")) {   // reuse of a rotated token: assume theft, end every session
            jdbc.sql("UPDATE idp.refresh_tokens SET revoked = true WHERE account_id = :a").param("a", account).update();
            throw new ApiException(401, "INVALID_REFRESH", "Invalid refresh token");
        }
        if (((java.sql.Timestamp) t.get("expires_at")).toInstant().isBefore(Instant.now())) throw new ApiException(401, "INVALID_REFRESH", "Refresh token expired");
        UUID[] who = membership(account);
        boolean active = who[1] != null ? "ACTIVE".equals(userStatus(who[1], who[0]))
            : jdbc.sql("SELECT count(*) FROM portal.resolve_subject(:s) WHERE status = 'ACTIVE' AND tenant_status = 'ACTIVE'").param("s", account).query(Integer.class).single() > 0;
        if (!active) throw new ApiException(401, "INVALID_REFRESH", "Account is not active");
        jdbc.sql("UPDATE idp.refresh_tokens SET revoked = true WHERE id = :id").param("id", t.get("id")).update();
        return tokens(account);
    }

    public void logout(String refreshToken) {
        jdbc.sql("UPDATE idp.refresh_tokens SET revoked = true WHERE token_hash = :h").param("h", sha256(refreshToken)).update();
    }

    public void revokeAll(UUID subject) { jdbc.sql("UPDATE idp.refresh_tokens SET revoked = true WHERE account_id = :a").param("a", subject).update(); }

    // ------------------------------------------------------------------ password and invitations
    public void changePassword(UUID subject, String current, String next) {
        checkPassword(next);
        String hash = jdbc.sql("SELECT password_hash FROM idp.accounts WHERE id = :id").param("id", subject).query(String.class).single();
        if (!encoder.matches(current, hash)) throw ApiException.invalid("currentPassword", "Current password is incorrect");
        jdbc.sql("UPDATE idp.accounts SET password_hash = :p WHERE id = :id").param("p", encoder.encode(next)).param("id", subject).update();
        revokeAll(subject);
    }

    /** Creates a pending IdP account and returns the one-time invitation token (delivery by e-mail comes with the notification module). */
    public String createInvitation(UUID subject, String email) {
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
        jdbc.sql("""
            INSERT INTO idp.accounts (id, email, status, invite_token_hash, invite_expires_at)
            VALUES (:id, :e, 'INVITED', :h, now() + (:d || ' days')::interval)""")
            .param("id", subject).param("e", email.trim()).param("h", sha256(token)).param("d", String.valueOf(props.inviteTtlDays())).update();
        return token;
    }

    public Map<String, Object> acceptInvite(String token, String password) {
        checkPassword(password);
        List<Map<String, Object>> rows = jdbc.sql("""
            SELECT id FROM idp.accounts WHERE invite_token_hash = :h AND status = 'INVITED' AND invite_expires_at > now()""")
            .param("h", sha256(token)).query().listOfRows();
        if (rows.isEmpty()) throw new ApiException(400, "INVALID_INVITE", "The invitation is invalid or has expired");
        UUID id = (UUID) rows.get(0).get("id");
        UUID[] who = membership(id);
        jdbc.sql("UPDATE idp.accounts SET password_hash = :p, status = 'ACTIVE', invite_token_hash = NULL, invite_expires_at = NULL WHERE id = :id")
            .param("p", encoder.encode(password)).param("id", id).update();
        if (who[1] == null) {   // not a CRM user: a customer-portal invitation
            jdbc.sql("SELECT portal.activate(:s)").param("s", id).query().listOfRows();
            return tokens(id);
        }
        TenantContext.run(who[0], () -> jdbc.sql("UPDATE identity.users SET status = 'ACTIVE', updated_at = now() WHERE id = :u AND status = 'INVITED'").param("u", who[1]).update());
        audit.write(who[0], who[1], null, "INVITE_ACCEPTED", "user", who[1], "SUCCESS", null, null, null);
        return tokens(id);
    }

    // ------------------------------------------------------------------ internals
    private Map<String, Object> tokens(UUID subject) {
        Instant now = Instant.now();
        Instant exp = now.plus(props.accessTtlMinutes(), ChronoUnit.MINUTES);
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer(props.issuer()).subject(subject.toString()).issuedAt(now).expiresAt(exp)
            .id(UUID.randomUUID().toString()).build();
        String access = jwt.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
        jdbc.sql("INSERT INTO idp.refresh_tokens (account_id, token_hash, expires_at) VALUES (:a, :h, :e)")
            .param("a", subject).param("h", sha256(refresh)).param("e", java.sql.Timestamp.from(now.plus(props.refreshTtlDays(), ChronoUnit.DAYS))).update();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accessToken", access); m.put("refreshToken", refresh); m.put("tokenType", "Bearer");
        m.put("expiresIn", props.accessTtlMinutes() * 60);
        return m;
    }

    /** {tenantId, userId} or {null, null}. */
    private UUID[] membership(UUID subject) {
        List<Map<String, Object>> r = jdbc.sql("SELECT * FROM identity.resolve_subject(:s)").param("s", subject).query().listOfRows();
        if (r.isEmpty()) {   // a customer-portal account has a tenant but no CRM user
            List<Map<String, Object>> pr = jdbc.sql("SELECT tenant_id FROM portal.resolve_subject(:s)").param("s", subject).query().listOfRows();
            return new UUID[] {pr.isEmpty() ? null : (UUID) pr.get(0).get("tenant_id"), null};
        }
        return new UUID[] {(UUID) r.get(0).get("tenant_id"), (UUID) r.get(0).get("user_id")};
    }
    private String userStatus(UUID user, UUID tenant) {
        return TenantContext.call(tenant, () -> jdbc.sql("SELECT status FROM identity.users WHERE id = :u").param("u", user).query(String.class).optional().orElse("NONE"));
    }
    private static ApiException invalid() { return new ApiException(401, "INVALID_CREDENTIALS", "Invalid email or password"); }

    static void checkPassword(String p) {
        if (p == null || p.length() < 10 || !p.matches(".*[A-Za-z].*") || !p.matches(".*\\d.*"))
            throw ApiException.invalid("password", "Password must be at least 10 characters and contain a letter and a digit");
    }
    private static String slugify(String s) {
        String x = s.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (x.length() < 3) x = "org-" + x;
        return x.length() > 30 ? x.substring(0, 30).replaceAll("-+$", "") : x;
    }
    private static byte[] randomBytes(int n) { byte[] b = new byte[n]; RNG.nextBytes(b); return b; }
    static String sha256(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
