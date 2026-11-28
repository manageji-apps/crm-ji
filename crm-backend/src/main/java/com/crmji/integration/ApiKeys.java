package com.crmji.integration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

final class ApiKeys {
    private static final SecureRandom RNG = new SecureRandom();
    private ApiKeys() {}
    static String newPrefix() { byte[] b = new byte[4]; RNG.nextBytes(b); return HexFormat.of().formatHex(b); }
    static String newSecret(int bytes) { byte[] b = new byte[bytes]; RNG.nextBytes(b); return Base64.getUrlEncoder().withoutPadding().encodeToString(b).replace('_', '-'); }
    static String hash(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
