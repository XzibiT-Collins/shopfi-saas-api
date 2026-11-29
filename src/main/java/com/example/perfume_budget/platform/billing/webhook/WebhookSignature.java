package com.example.perfume_budget.platform.billing.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** HMAC-SHA512 of the RAW body with the environment's secret key, compared in constant time (billing.md 12.2). */
public final class WebhookSignature {

    private static final int HEX_LENGTH = 128;

    private WebhookSignature() {
    }

    /** Exactly 128 hexadecimal characters: the only shape worth a secret lookup (checked before any settings or key read). */
    public static boolean wellFormed(String header) {
        if (header == null || header.length() != HEX_LENGTH) {
            return false;
        }
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    public static byte[] hmac(String secretKey, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            return mac.doFinal(rawBody);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA512 unavailable");
        }
    }

    /** True only for a well-formed 128-hex-character header equal to the HMAC of {@code rawBody}; never throws on bad input. */
    public static boolean valid(String secretKey, byte[] rawBody, String header) {
        if (secretKey == null || header == null || header.length() != HEX_LENGTH) {
            return false;
        }
        byte[] given;
        try {
            given = HexFormat.of().parseHex(header);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(hmac(secretKey, rawBody), given);
    }
}
