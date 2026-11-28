package com.crmji.auth;

import com.crmji.audit.AuditService;
import com.crmji.security.CrmPrincipal;
import com.crmji.shared.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Optional second factor (TOTP). Setup creates an unconfirmed secret; it only takes effect once the user proves they can produce a code. A time step can be
 * used once (replay protection), recovery codes are single use and stored hashed, and a login challenge allows five wrong codes before it is destroyed.
 */
@Service
public class MfaService {
    private static final SecureRandom RNG = new SecureRandom();
    private static final String RECOVERY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final AuditService audit;
    public MfaService(JdbcClient jdbc, PasswordEncoder encoder, AuditService audit) { this.jdbc = jdbc; this.encoder = encoder; this.audit = audit; }

    boolean enabled(UUID account) {
        return jdbc.sql("SELECT count(*) FROM idp.mfa_factors WHERE account_id = :a AND confirmed").param("a", account).query(Integer.class).single() > 0;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> status() {
        UUID a = CrmPrincipal.require().subject();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled(a));
        m.put("recoveryCodesLeft", jdbc.sql("SELECT coalesce(cardinality(recovery_hashes), 0) FROM idp.mfa_factors WHERE account_id = :a AND confirmed").param("a", a).query(Integer.class).optional().orElse(0));
        return m;
    }

    @Transactional
    public Map<String, Object> setup() {
        CrmPrincipal p = CrmPrincipal.require();
        if (enabled(p.subject())) throw ApiException.conflict("MFA_ALREADY_ON", "Two-factor authentication is already on. Turn it off first to set it up again.");
        String secret = Totp.newSecret();
        jdbc.sql("""
            INSERT INTO idp.mfa_factors (account_id, secret) VALUES (:a, :s)
            ON CONFLICT (account_id) DO UPDATE SET secret = :s, confirmed = false, recovery_hashes = '{}', last_step = 0, created_at = now()""")
            .param("a", p.subject()).param("s", secret).update();
        String label = java.net.URLEncoder.encode("CRM-Ji:" + p.email(), StandardCharsets.UTF_8).replace("+", "%20");
        return Map.of("secret", secret, "otpauthUri", "otpauth://totp/" + label + "?secret=" + secret + "&issuer=CRM-Ji&algorithm=SHA1&digits=6&period=30");
    }

    @Transactional
    public Map<String, Object> enable(String code) {
        CrmPrincipal p = CrmPrincipal.require();
        Map<String, Object> f = jdbc.sql("SELECT * FROM idp.mfa_factors WHERE account_id = :a AND NOT confirmed").param("a", p.subject()).query().listOfRows().stream().findFirst()
            .orElseThrow(() -> ApiException.conflict("MFA_NOT_STARTED", "Start the setup first"));
        long step = Totp.verify((String) f.get("secret"), code);
        if (step < 0) throw ApiException.invalid("code", "That code is not right. Check the time on your phone and try the next code.");
        List<String> plain = new ArrayList<>();
        List<String> hashed = new ArrayList<>();
        for (int i = 0; i < 8; i++) { String c = recoveryCode(); plain.add(c); hashed.add(AuthService.sha256(c.replace("-", ""))); }
        jdbc.sql("UPDATE idp.mfa_factors SET confirmed = true, confirmed_at = now(), last_step = :s, recovery_hashes = :h WHERE account_id = :a")
            .param("s", step).param("h", hashed.toArray(new String[0])).param("a", p.subject()).update();
        audit.record("MFA_ENABLED", "user", p.userId(), Map.of());
        return Map.of("enabled", true, "recoveryCodes", plain);
    }

    @Transactional
    public void disable(String password, String code) {
        CrmPrincipal p = CrmPrincipal.require();
        String hash = jdbc.sql("SELECT password_hash FROM idp.accounts WHERE id = :id").param("id", p.subject()).query(String.class).single();
        if (!encoder.matches(password == null ? "" : password, hash)) throw ApiException.invalid("password", "Password is incorrect");
        if (!checkCode(p.subject(), code)) throw ApiException.invalid("code", "That code is not right");
        jdbc.sql("DELETE FROM idp.mfa_factors WHERE account_id = :a").param("a", p.subject()).update();
        jdbc.sql("UPDATE idp.refresh_tokens SET revoked = true WHERE account_id = :a").param("a", p.subject()).update();
        audit.record("MFA_DISABLED", "user", p.userId(), Map.of());
    }

    /** Accepts a current authenticator code (once per time step) or an unused recovery code, which is consumed. */
    @Transactional
    public boolean checkCode(UUID account, String submitted) {
        if (submitted == null) return false;
        String code = submitted.trim().replace(" ", "");
        Map<String, Object> f = jdbc.sql("SELECT * FROM idp.mfa_factors WHERE account_id = :a AND confirmed FOR UPDATE").param("a", account).query().listOfRows().stream().findFirst().orElse(null);
        if (f == null) return false;
        if (code.matches("\\d{6}")) {
            long step = Totp.verify((String) f.get("secret"), code);
            if (step < 0 || step <= ((Number) f.get("last_step")).longValue()) return false;
            jdbc.sql("UPDATE idp.mfa_factors SET last_step = :s WHERE account_id = :a").param("s", step).param("a", account).update();
            return true;
        }
        String h = AuthService.sha256(code.toUpperCase().replace("-", ""));
        return jdbc.sql("UPDATE idp.mfa_factors SET recovery_hashes = array_remove(recovery_hashes, :h) WHERE account_id = :a AND :h = ANY(recovery_hashes)")
            .param("h", h).param("a", account).update() > 0;
    }

    private static String recoveryCode() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) { if (i == 5) sb.append('-'); sb.append(RECOVERY_ALPHABET.charAt(RNG.nextInt(RECOVERY_ALPHABET.length()))); }
        return sb.toString();
    }
}
