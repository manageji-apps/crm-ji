package com.crmji;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Two-factor sign-in. The authenticator side is implemented independently here (RFC 6238) so the server code is not tested against itself. */
class MfaTest extends ApiTestBase {
    private static String code(String base32, long step) throws Exception {
        String a = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buf = 0, bits = 0;
        for (char c : base32.toCharArray()) { buf = (buf << 5) | a.indexOf(c); bits += 5; if (bits >= 8) { out.write((buf >> (bits - 8)) & 0xff); bits -= 8; } }
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(out.toByteArray(), "HmacSHA1"));
        byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
        int o = h[h.length - 1] & 0xf;
        int bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
        return String.format("%06d", bin % 1_000_000);
    }
    private static long now() { return System.currentTimeMillis() / 30000; }

    @Test
    void secondFactorGuardsLoginAndRecoveryCodesWorkOnce() throws Exception {
        Session u = register("Mfa " + uniq());
        Resp setup = post("/api/v1/auth/mfa/setup", u, Map.of());
        assertThat(setup.status()).isEqualTo(200);
        String secret = setup.text("secret");
        assertThat(setup.text("otpauthUri")).startsWith("otpauth://totp/").contains("secret=" + secret);
        // until confirmed it does not change the login
        assertThat(post("/api/v1/auth/login", null, Map.of("email", u.email(), "password", PW)).text("accessToken")).isNotNull();
        assertThat(post("/api/v1/auth/mfa/enable", u, Map.of("code", "000000")).status()).as("wrong code").isEqualTo(422);
        Resp en = post("/api/v1/auth/mfa/enable", u, Map.of("code", code(secret, now())));
        assertThat(en.status()).as(en.body().toString()).isEqualTo(200);
        List<String> recovery = om.convertValue(en.body().get("recoveryCodes"), om.getTypeFactory().constructCollectionType(List.class, String.class));
        assertThat(recovery).hasSize(8);
        assertThat(owner.queryForObject("SELECT recovery_hashes::text FROM idp.mfa_factors f JOIN idp.accounts a ON a.id = f.account_id WHERE lower(a.email) = lower(?)", String.class, u.email()))
            .as("recovery codes are stored hashed").doesNotContain(recovery.get(0).replace("-", ""));

        // password alone no longer gives a session
        Resp l = post("/api/v1/auth/login", null, Map.of("email", u.email(), "password", PW));
        assertThat(l.status()).isEqualTo(200);
        assertThat(l.body().path("mfaRequired").asBoolean()).isTrue();
        assertThat(l.text("accessToken")).isNull();
        String ch = l.text("challengeToken");
        assertThat(post("/api/v1/auth/mfa/verify", null, Map.of("challengeToken", ch, "code", "123456")).status()).isEqualTo(401);
        // the same time step cannot be replayed (enable already consumed the current one), so use the next step the server accepts
        Resp ok = post("/api/v1/auth/mfa/verify", null, Map.of("challengeToken", ch, "code", code(secret, now() + 1)));
        assertThat(ok.status()).as(ok.body().toString()).isEqualTo(200);
        assertThat(ok.text("accessToken")).isNotBlank();
        assertThat(post("/api/v1/auth/mfa/verify", null, Map.of("challengeToken", ch, "code", code(secret, now() + 1))).status()).as("challenge is single use").isEqualTo(401);
        Resp me = get("/api/v1/auth/me", new Session(ok.text("accessToken"), null, null, null, u.email()));
        assertThat(me.status()).isEqualTo(200);

        // a recovery code logs in once
        String rc = recovery.get(0);
        String ch2 = post("/api/v1/auth/login", null, Map.of("email", u.email(), "password", PW)).text("challengeToken");
        assertThat(post("/api/v1/auth/mfa/verify", null, Map.of("challengeToken", ch2, "code", rc)).status()).isEqualTo(200);
        String ch3 = post("/api/v1/auth/login", null, Map.of("email", u.email(), "password", PW)).text("challengeToken");
        assertThat(post("/api/v1/auth/mfa/verify", null, Map.of("challengeToken", ch3, "code", rc)).status()).as("recovery code already used").isEqualTo(401);

        // five wrong codes destroy the challenge, even if the sixth is right
        String ch4 = post("/api/v1/auth/login", null, Map.of("email", u.email(), "password", PW)).text("challengeToken");
        for (int i = 0; i < 5; i++) assertThat(post("/api/v1/auth/mfa/verify", null, Map.of("challengeToken", ch4, "code", "000000")).status()).isEqualTo(401);
        assertThat(post("/api/v1/auth/mfa/verify", null, Map.of("challengeToken", ch4, "code", recovery.get(1))).status()).as("challenge is gone").isEqualTo(401);

        // turning it off needs the password and a code
        Session fresh = login2(u, recovery.get(2));
        assertThat(post("/api/v1/auth/mfa/disable", fresh, Map.of("password", "wrong-password1", "code", recovery.get(3))).status()).isEqualTo(422);
        assertThat(post("/api/v1/auth/mfa/disable", fresh, Map.of("password", PW, "code", recovery.get(3))).status()).isEqualTo(204);
        assertThat(post("/api/v1/auth/login", null, Map.of("email", u.email(), "password", PW)).text("accessToken")).as("plain login again").isNotNull();
        assertThat(auditCount(u.tenantId(), "MFA_ENABLED")).isEqualTo(1);
        assertThat(auditCount(u.tenantId(), "MFA_DISABLED")).isEqualTo(1);
    }

    private Session login2(Session u, String recoveryCode) throws Exception {
        String ch = post("/api/v1/auth/login", null, Map.of("email", u.email(), "password", PW)).text("challengeToken");
        Resp r = post("/api/v1/auth/mfa/verify", null, Map.of("challengeToken", ch, "code", recoveryCode));
        assertThat(r.status()).isEqualTo(200);
        return new Session(r.text("accessToken"), r.text("refreshToken"), u.tenantId(), u.userId(), u.email());
    }
}
