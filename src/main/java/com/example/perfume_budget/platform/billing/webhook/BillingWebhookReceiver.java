package com.example.perfume_budget.platform.billing.webhook;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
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

    private final WebhookConfigCache config;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;

    public BillingWebhookReceiver(WebhookConfigCache config, JdbcTemplate jdbc, MeterRegistry meters) {
        this.config = config;
        this.jdbc = jdbc;
        this.meters = meters;
    }

    public Result receive(BillingEnvironment env, byte[] rawBody, String signatureHeader) {
        Optional<String> secret = config.secret(env);
        if (secret.isEmpty() || !WebhookSignature.valid(secret.get(), rawBody, signatureHeader)) {
            return invalid(env);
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
            String payload = subject(event, data); // identifiers only: the body (customer e-mail, card data) is never stored
            String bodyHash = DedupeKey.sha256Hex(rawBody);
            // a PreparedStatementCreator, not argument binding: Spring's StatementCreatorUtils prints every bound value at TRACE
            // and the payload carries the customer e-mail and the authorization data (billing.md 12.1: never log a body)
            List<Long> inserted = jdbc.query(con -> {
                java.sql.PreparedStatement ps = con.prepareStatement("INSERT INTO master.billing_webhook_events (environment, dedupe_key, "
                        + "event_type, reference, body_hash, payload, status, processed_at) VALUES (?,?,?,?,?,?,?, CASE WHEN ? THEN NULL ELSE now() END) "
                        + "ON CONFLICT (environment, dedupe_key) DO NOTHING RETURNING id");
                ps.setString(1, env.name());
                ps.setString(2, dedupe);
                ps.setString(3, event);
                ps.setString(4, reference);
                ps.setString(5, bodyHash);
                ps.setString(6, payload);
                ps.setString(7, handled ? "RECEIVED" : "IGNORED");
                ps.setBoolean(8, handled);
                return ps;
            }, (rs, i) -> rs.getLong(1));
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

    /**
     * The minimal record the worker needs: the event name and the identifiers of its subject. Everything else in the body
     * (customer e-mail, authorization, amounts: all re-verified with Paystack anyway) is dropped, so the durable table holds no
     * personal or card data and a driver-level log can never print it. The hash of the raw body is kept for forensics.
     */
    static String subject(String event, JsonNode data) {
        com.fasterxml.jackson.databind.node.ObjectNode out = JSON.createObjectNode();
        out.put("event", event);
        com.fasterxml.jackson.databind.node.ObjectNode d = out.putObject("data");
        for (String f : new String[]{"id", "reference", "transaction_reference", "refund_reference", "status"}) {
            JsonNode v = data.get(f);
            if (v != null && v.isTextual()) {
                d.put(f, clip(v.asText()));
            } else if (v != null && v.isNumber()) {
                d.set(f, v);
            }
        }
        JsonNode tx = data.get("transaction");
        if (tx != null && tx.hasNonNull("reference") && tx.get("reference").isTextual()) {
            d.putObject("transaction").put("reference", clip(tx.get("reference").asText()));
        }
        return out.toString();
    }

    /** The uniform rejection: ONLY a counter is incremented (no event row, no DB write, no body logged). */
    public Result invalid(BillingEnvironment env) {
        meters.counter("shopfi.billing.webhook.invalid", "env", env.name()).increment();
        return Result.INVALID_SIGNATURE;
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
