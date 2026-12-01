package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.member.MemberIdempotency;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * The idempotency of the console's money and access POSTs (billing.md section 1, 21 item 24): the replay store of the member API with
 * the scope {@code (platform admin, endpoint)}: the admin id is stored negated in the tenant column (a tenant id is always positive), so
 * the two scopes can never meet. The same key with the same request replays the FIRST answer (status and body, no second charge, no
 * second audit row); another request under the key is {@code 409 IDEMPOTENCY_KEY_REUSED}. An answer that is an ERROR is not stored: the
 * key is freed, because every error of these endpoints means nothing was changed: a refund whose outcome is unknown, and a refund that
 * Paystack accepted but whose result could not be applied here (BILL-06b L3), answer {@code 202}, which IS stored, so a retry with the same
 * key can never send a second refund. Bodies are never logged; nothing stored carries a secret or an authorization.
 */
@Component
public class AdminIdempotency {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final MemberIdempotency store;

    public AdminIdempotency(MemberIdempotency store) {
        this.store = store;
    }

    /** 400 IDEMPOTENCY_KEY_REQUIRED / IDEMPOTENCY_KEY_INVALID. */
    public static String requireKey(String header) {
        return MemberIdempotency.requireKey(header == null ? null : header.strip());
    }

    public ConsoleViews.Answer run(long adminId, String endpoint, String key, JsonNode request, Supplier<ConsoleViews.Answer> work) {
        long scope = -Math.abs(adminId == 0 ? 1 : adminId);
        Optional<MemberIdempotency.Stored> prior = store.begin(scope, endpoint, key, hash(endpoint, request));
        if (prior.isPresent()) {
            try {
                return new ConsoleViews.Answer(prior.get().status(), JSON.readTree(prior.get().body()));
            } catch (java.io.IOException e) {
                throw new IllegalStateException("stored answer is not JSON");
            }
        }
        ConsoleViews.Answer answer;
        try {
            answer = work.get();
        } catch (RuntimeException e) {
            store.abandon(scope, endpoint, key);
            throw e;
        }
        store.complete(scope, endpoint, key, answer.status(), answer.body().toString());
        return answer;
    }

    static String hash(String endpoint, JsonNode request) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update(endpoint.getBytes(StandardCharsets.UTF_8));
            d.update((byte) '\n');
            d.update(canonical(request).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Key order of an object never matters: two spellings of the same request are one request. */
    static String canonical(JsonNode n) {
        if (n == null || n.isNull()) {
            return "null";
        }
        if (n.isObject()) {
            TreeMap<String, String> sorted = new TreeMap<>();
            for (Iterator<String> it = n.fieldNames(); it.hasNext(); ) {
                String f = it.next();
                sorted.put(f, canonical(n.get(f)));
            }
            StringBuilder b = new StringBuilder("{");
            sorted.forEach((k, v) -> b.append(com.fasterxml.jackson.databind.node.TextNode.valueOf(k).toString()).append(':').append(v).append(','));
            return b.append('}').toString();
        }
        if (n.isArray()) {
            StringBuilder b = new StringBuilder("[");
            n.forEach(x -> b.append(canonical(x)).append(','));
            return b.append(']').toString();
        }
        return n.toString();
    }
}
