package com.example.perfume_budget.platform.billing.card;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/**
 * The keyed hashes of billing.md 5.7 and 21 item 35: HMAC-SHA-256 (hex) of the owner e-mail and of Paystack's card fingerprint,
 * per environment, with {@code billing.card-fingerprint.key} (its own secret). Never a plain hash, never reversible, never
 * logged. In the dev and test profiles a fixed development key is used when none is configured; anywhere else a missing key
 * makes {@link #available()} false, and the card step then does not apply (a signup without a card is never blocked by a
 * missing hash key, and a card is never accepted without the means to apply the one-trial rule).
 * Also the SHA-256 of the card setup token (a random 160-bit value: a plain hash is the right tool for a high-entropy secret).
 */
@Component
public class CardHasher {

    static final String DEV_KEY = "dev-insecure-change-me-card-fingerprint";
    private final byte[] key;

    public CardHasher(Environment env, @Value("${billing.card-fingerprint.key:}") String configured) {
        boolean lenient = env.acceptsProfiles(Profiles.of("dev", "test")) && !env.acceptsProfiles(Profiles.of("prod"));
        String k = configured == null || configured.isBlank() ? (lenient ? DEV_KEY : "") : configured;
        this.key = k.isEmpty() ? null : k.getBytes(StandardCharsets.UTF_8);
    }

    public boolean available() {
        return key != null;
    }

    /** HMAC of the lower-cased e-mail, domain-separated and bound to the environment. */
    public String email(BillingEnvironment env, String email) {
        return hmac("email|" + env.name() + "|" + (email == null ? "" : email.strip().toLowerCase(Locale.ROOT)));
    }

    /** HMAC of Paystack's card signature (the fingerprint), bound to the environment. Also {@code signature_hmac}. */
    public String card(BillingEnvironment env, String signature) {
        return hmac("card|" + env.name() + "|" + signature);
    }

    /** Hash of the e-mail for the velocity counters (no environment: the abuse limits are platform-wide). */
    public String emailForCounters(String email) {
        return hmac("counter|" + (email == null ? "" : email.strip().toLowerCase(Locale.ROOT)));
    }

    private String hmac(String data) {
        if (key == null) {
            throw new IllegalStateException("billing.card-fingerprint.key is not configured");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC failed");
        }
    }

    public static String sha256(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Constant-time comparison of two hex digests. */
    public static boolean constantTimeEquals(String a, String b) {
        return a != null && b != null && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String toString() {
        return "CardHasher[available=" + available() + "]";
    }
}
