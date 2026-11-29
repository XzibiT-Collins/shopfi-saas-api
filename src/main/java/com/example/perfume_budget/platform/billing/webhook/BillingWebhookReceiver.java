package com.example.perfume_budget.platform.billing.webhook;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.paystack.CredentialAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The receiving half of the Paystack webhook (billing.md 12): the signature is verified on the RAW bytes BEFORE any JSON
 * parsing, with the secret of the environment in the PATH; an unconfigured environment answers exactly like a wrong signature.
 * A valid event is stored durably ({@code insert ... on conflict do nothing}) and acknowledged only after that insert committed
 * (this method runs without a surrounding transaction: the single INSERT auto-commits); processing is asynchronous.
 * Nothing here ever logs a body, a signature or a secret.
 */
@Service
public class BillingWebhookReceiver {

    public enum Result { ACCEPTED, DUPLICATE, IGNORED, INVALID_SIGNATURE, MALFORMED, UNAVAILABLE }

    /** Events that are processed; every other event (and pending / processing refunds) is stored as IGNORED. */
    static final Set<String> HANDLED = Set.of("charge.success", "charge.failed", "refund.processed", "refund.failed", "charge.dispute.create");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final CredentialAccess credentials;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;

    public BillingWebhookReceiver(CredentialAccess credentials, JdbcTemplate jdbc, MeterRegistry meters) {
        this.credentials = credentials;
        this.jdbc = jdbc;
        this.meters = meters;
    }

    public Result receive(BillingEnvironment env, byte[] rawBody, String signatureHeader) {
        Optional<String> secret = credentials.secretKey(env);
        if (secret.isEmpty() || !WebhookSignature.valid(secret.get(), rawBody, signatureHeader)) {
            meters.counter("shopfi.billing.webhook.invalid", "env", env.name()).increment(); // the ONLY effect
            return Result.INVALID_SIGNATURE;
        }
        JsonNode root;
        try {
            root = JSON.readTree(rawBody);
        } catch (IOException e) {
            return Result.MALFORMED;
        }
        if (root == null || !root.isObject() || !root.hasNonNull("event") || !root.get("event").isTextual()
                || !root.has("data") || !root.get("data").isObject()) {
            return Result.MALFORMED;
        }
        String event = root.get("event").asText();
        if (event.isBlank() || event.length() > 60) {
            return Result.MALFORMED;
        }
        JsonNode data = root.get("data");
        String dedupe = DedupeKey.of(event, data, rawBody);
        String reference = reference(data);
        boolean handled = HANDLED.contains(event);
        meters.counter("shopfi.billing.webhook.received", "env", env.name(), "event", handled ? event : "other").increment();
        try {
            List<Long> inserted = jdbc.query("INSERT INTO master.billing_webhook_events (environment, dedupe_key, event_type, reference, "
                            + "body_hash, payload, status, processed_at) VALUES (?,?,?,?,?,?,?, CASE WHEN ? THEN NULL ELSE now() END) "
                            + "ON CONFLICT (environment, dedupe_key) DO NOTHING RETURNING id", (rs, i) -> rs.getLong(1),
                    env.name(), dedupe, event, reference, DedupeKey.sha256Hex(rawBody), new String(rawBody, StandardCharsets.UTF_8),
                    handled ? "RECEIVED" : "IGNORED", handled);
            jdbc.update("UPDATE master.billing_paystack_credentials SET last_webhook_at = now() WHERE environment = ?", env.name());
            if (inserted.isEmpty()) {
                meters.counter("shopfi.billing.webhook.duplicate", "env", env.name()).increment();
                return Result.DUPLICATE;
            }
            return handled ? Result.ACCEPTED : Result.IGNORED;
        } catch (DataAccessException e) {
            return Result.UNAVAILABLE; // 503: Paystack redelivers
        }
    }

    /** data.reference, else data.transaction_reference, else data.transaction.reference (never null-throws). */
    static String reference(JsonNode data) {
        for (String f : new String[]{"reference", "transaction_reference"}) {
            if (data.hasNonNull(f) && data.get(f).isTextual()) {
                return clip(data.get(f).asText());
            }
        }
        JsonNode tx = data.get("transaction");
        if (tx != null && tx.hasNonNull("reference") && tx.get("reference").isTextual()) {
            return clip(tx.get("reference").asText());
        }
        return null;
    }

    private static String clip(String s) {
        return s.length() > 100 ? s.substring(0, 100) : s;
    }
}
