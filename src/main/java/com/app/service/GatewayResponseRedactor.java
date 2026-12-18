package com.app.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.regex.Pattern;

/**
 * PAY-02 AC3: the copy of a payment provider answer that may be stored in {@code payments.gateway_response}.
 *
 * <p><b>Whitelist.</b> Only the keys listed here are copied, and only as scalars; everything else is dropped, including
 * every key the provider adds in the future. Never kept: the customer object (e-mail, name, phone, customer code), the IP
 * address, metadata, the authorization object (authorization code, bin, signature, expiry, bank, account name), fee
 * breakdowns, logs and history. Of the card only the brand and the last four digits survive (enough for support to match a
 * receipt).
 *
 * <p>Nothing in the application reads the stored value back: settlement uses the provider values it is given directly and
 * keeps what it needs in dedicated columns ({@code status}, {@code payment_method}, {@code failure_reason}, {@code paid_at},
 * {@code amount}, {@code currency}). The copy is for support and audit only.
 *
 * <p>Accepted input: a webhook body ({@code {"event": ..., "data": {transaction}}}) or a bare transaction object (the
 * verify answer). The result always carries {@code "_redacted": 1}, which is how the retention job
 * ({@link com.app.task.GatewayResponseRetentionJob}) recognises an already reduced value; a value that cannot be parsed, or is not an
 * object, becomes just that marker. Pure function, never logs.
 */
public final class GatewayResponseRedactor {

    /** Marker key (and whitelist version) of a reduced value. */
    public static final String MARKER = "_redacted";
    static final int VERSION = 1;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_TEXT = 120;
    private static final Pattern LAST4 = Pattern.compile("^[0-9]{4}$");

    /** Transaction keys copied as text (clipped). */
    private static final List<String> TEXT_KEYS = List.of(
            "reference", "status", "currency", "channel", "gateway_response", "domain", "paid_at", "paidAt", "created_at",
            "createdAt");
    /** Transaction keys copied as numbers only. */
    private static final List<String> NUMBER_KEYS = List.of("id", "amount", "requested_amount", "fees");

    private GatewayResponseRedactor() {
    }

    /** The reduced JSON for {@code raw}; {@code null} only for a null or blank input. */
    public static String redact(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode root;
        try {
            root = JSON.readTree(raw);
        } catch (Exception e) {
            root = null;
        }
        return reduce(root).toString();
    }

    /** True when {@code json} is already a reduced value (carries the marker at top level). */
    public static boolean isRedacted(String json) {
        if (json == null) {
            return true;
        }
        try {
            JsonNode n = JSON.readTree(json);
            return n != null && n.isObject() && n.has(MARKER);
        } catch (Exception e) {
            return false;
        }
    }

    static ObjectNode reduce(JsonNode root) {
        ObjectNode out = JSON.createObjectNode();
        out.put(MARKER, VERSION);
        if (root == null || !root.isObject()) {
            return out;
        }
        JsonNode tx = root;
        JsonNode data = root.get("data");
        JsonNode event = root.get("event");
        if (event != null && event.isTextual() && ((data != null && data.isObject()) || root.has(MARKER))) {
            out.put("event", clip(event.asText()));
        }
        if (data != null && data.isObject()) {
            tx = data;
        }
        for (String k : TEXT_KEYS) {
            JsonNode v = tx.get(k);
            if (v != null && v.isTextual()) {
                out.put(k, clip(v.asText()));
            }
        }
        for (String k : NUMBER_KEYS) {
            JsonNode v = tx.get(k);
            if (v != null && v.isNumber()) {
                out.set(k, v);
            }
        }
        // a value reduced before keeps its card (idempotent: reducing twice equals reducing once)
        JsonNode auth = root.has(MARKER) ? root.get("card") : tx.get("authorization");
        if (auth != null && auth.isObject()) {
            JsonNode brand = auth.get("brand");
            JsonNode last4 = auth.get("last4");
            ObjectNode card = JSON.createObjectNode();
            if (brand != null && brand.isTextual()) {
                card.put("brand", clip(brand.asText(), 30));
            }
            if (last4 != null && last4.isTextual() && LAST4.matcher(last4.asText()).matches()) {
                card.put("last4", last4.asText());
            }
            if (!card.isEmpty()) {
                out.set("card", card);
            }
        }
        return out;
    }

    private static String clip(String s) {
        return clip(s, MAX_TEXT);
    }

    private static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }
}
