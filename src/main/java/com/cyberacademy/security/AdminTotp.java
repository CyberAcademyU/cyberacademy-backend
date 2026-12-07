package com.cyberacademy.security;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** RFC 6238 with the defaults used by common authenticator apps. */
final class AdminTotp {
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private AdminTotp() {}

    static String base32(byte[] secret) {
        StringBuilder out = new StringBuilder();
        int buffer = 0, bits = 0;
        for (byte b : secret) {
            buffer = (buffer << 8) | (b & 255);
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                out.append(BASE32.charAt((buffer >>> bits) & 31));
            }
        }
        if (bits > 0) out.append(BASE32.charAt((buffer << (5 - bits)) & 31));
        return out.toString();
    }

    static String code(byte[] secret, long counter, int digits) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret, "HmacSHA1"));
            byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(counter).array());
            int value = ByteBuffer.wrap(h).getInt(h[h.length - 1] & 15) & Integer.MAX_VALUE;
            return String.format(Locale.ROOT, "%0" + digits + "d",
                    value % (digits == 8 ? 100000000 : 1000000));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TOTP unavailable", e);
        }
    }

    static long acceptedCounter(byte[] secret, String submitted, long epochSeconds, long lastUsed) {
        if (submitted == null || !submitted.matches("[0-9]{6}")) return -1;
        long current = Math.floorDiv(epochSeconds, 30);
        byte[] actual = submitted.getBytes(StandardCharsets.US_ASCII);
        long accepted = -1;
        for (long step = current - 1; step <= current + 1; step++) {
            if (step >= 0 && MessageDigest.isEqual(actual, code(secret, step, 6).getBytes(StandardCharsets.US_ASCII))
                    && step > lastUsed) accepted = step;
        }
        return accepted;
    }
}
