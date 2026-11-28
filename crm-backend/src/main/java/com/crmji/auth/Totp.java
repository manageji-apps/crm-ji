package com.crmji.auth;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** RFC 6238 time-based one-time passwords (HMAC-SHA1, 6 digits, 30 s) with RFC 4648 base32 secrets, as every authenticator app expects. */
final class Totp {
    private static final String B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final SecureRandom RNG = new SecureRandom();
    static final int PERIOD = 30;
    private Totp() {}

    static String newSecret() { byte[] b = new byte[20]; RNG.nextBytes(b); return base32(b); }

    static String base32(byte[] in) {
        StringBuilder sb = new StringBuilder();
        int buffer = 0, bits = 0;
        for (byte x : in) {
            buffer = (buffer << 8) | (x & 0xff); bits += 8;
            while (bits >= 5) { sb.append(B32.charAt((buffer >> (bits - 5)) & 31)); bits -= 5; }
        }
        if (bits > 0) sb.append(B32.charAt((buffer << (5 - bits)) & 31));
        return sb.toString();
    }
    static byte[] unbase32(String s) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0, bits = 0;
        for (char c : s.toUpperCase().replace(" ", "").toCharArray()) {
            int v = B32.indexOf(c);
            if (v < 0) throw new IllegalArgumentException("not base32");
            buffer = (buffer << 5) | v; bits += 5;
            if (bits >= 8) { out.write((buffer >> (bits - 8)) & 0xff); bits -= 8; }
        }
        return out.toByteArray();
    }

    static String code(String secret, long step) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(unbase32(secret), "HmacSHA1"));
            byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
            int o = h[h.length - 1] & 0xf;
            int bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
            return String.format("%06d", bin % 1_000_000);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static long currentStep() { return System.currentTimeMillis() / 1000 / PERIOD; }

    /** @return the matching time step (so the caller can refuse its reuse), or -1. One step of clock drift either way is tolerated. */
    static long verify(String secret, String submitted) {
        if (submitted == null || !submitted.matches("\\d{6}")) return -1;
        long now = currentStep();
        for (long s = now - 1; s <= now + 1; s++)
            if (java.security.MessageDigest.isEqual(code(secret, s).getBytes(), submitted.getBytes())) return s;
        return -1;
    }
}
