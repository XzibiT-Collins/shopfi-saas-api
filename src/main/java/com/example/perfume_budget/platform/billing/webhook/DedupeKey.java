package com.example.perfume_budget.platform.billing.webhook;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * billing.md 12.4: {@code ident = first present of data.id, data.reference, data.refund_reference};
 * {@code dedupeKey = hex SHA-256 of event|ident|data.status}; fallback the hex SHA-256 of the raw body.
 */
public final class DedupeKey {

    private DedupeKey() {
    }

    public static String of(String event, JsonNode data, byte[] rawBody) {
        String ident = first(data, "id", "reference", "refund_reference");
        if (ident == null) {
            return sha256Hex(rawBody);
        }
        String status = data.hasNonNull("status") ? data.get("status").asText() : "";
        return sha256Hex((event + "|" + ident + "|" + status).getBytes(StandardCharsets.UTF_8));
    }

    private static String first(JsonNode data, String... fields) {
        for (String f : fields) {
            JsonNode v = data.get(f);
            if (v != null && !v.isNull() && !v.isContainerNode()) {
                return v.asText();
            }
        }
        return null;
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
