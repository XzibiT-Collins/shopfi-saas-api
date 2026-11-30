package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.card.CardHasher;
import com.example.perfume_budget.utils.CheckoutFingerprint;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The idempotency replay store of the member money POSTs (billing.md section 1, 21 item 24): keyed by (tenant, endpoint, key), kept
 * 24 hours, holds the SHA-256 of the request and the FIRST answer. The same key with the same request replays that answer (no second
 * charge, no second audit row); the same key with another request is {@code 409 IDEMPOTENCY_KEY_REUSED}; the same key while the
 * first request is still running is {@code 409 PAYMENT_PENDING} (retry shortly). Each step runs in its OWN transaction, never
 * wrapping the Paystack call. A stored body never carries an authorization or a secret (the answers are the member views).
 */
@Component
public class MemberIdempotency {

    /** A stored first answer. */
    public record Stored(int status, String body) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public MemberIdempotency(JdbcTemplate jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 400 {@code IDEMPOTENCY_KEY_REQUIRED} / {@code IDEMPOTENCY_KEY_INVALID}: presence and format of the header. */
    public static String requireKey(String header) {
        if (header == null || header.isBlank()) {
            throw BillingErrors.idempotencyKeyRequired();
        }
        if (!CheckoutFingerprint.IDEMPOTENCY_KEY.matcher(header).matches()) {
            throw BillingErrors.idempotencyKeyInvalid();
        }
        return header;
    }

    /**
     * Claims the key. Empty: this request owns it and runs. A present value: a replay of the first answer. Throws 409 for another
     * request under the same key and for a first request that is still running.
     */
    public Optional<Stored> begin(long tenantId, String endpoint, String key, String requestHash) {
        return tx.execute(st -> {
            jdbc.update("DELETE FROM master.billing_idempotency_keys WHERE tenant_id = ? AND endpoint = ? AND idem_key = ? "
                    + "AND created_at < now() - interval '24 hours'", tenantId, endpoint, key);
            int inserted = jdbc.update("INSERT INTO master.billing_idempotency_keys (tenant_id, endpoint, idem_key, request_hash) "
                    + "VALUES (?,?,?,?) ON CONFLICT DO NOTHING", tenantId, endpoint, key, requestHash);
            if (inserted == 1) {
                return Optional.<Stored>empty();
            }
            return jdbc.query("SELECT request_hash, state, response_status, response_body FROM master.billing_idempotency_keys "
                    + "WHERE tenant_id = ? AND endpoint = ? AND idem_key = ?", rs -> {
                if (!rs.next()) {
                    throw BillingErrors.paymentPending(null);
                }
                if (!CardHasher.constantTimeEquals(rs.getString(1), requestHash)) {
                    throw BillingErrors.idempotencyKeyReused();
                }
                if (!"DONE".equals(rs.getString(2))) {
                    throw BillingErrors.paymentPending(null);
                }
                return Optional.of(new Stored(rs.getInt(3), rs.getString(4)));
            }, tenantId, endpoint, key);
        });
    }

    /** Stores the first answer. */
    public void complete(long tenantId, String endpoint, String key, int status, String body) {
        tx.executeWithoutResult(st -> jdbc.update("UPDATE master.billing_idempotency_keys SET state = 'DONE', response_status = ?, response_body = ? "
                + "WHERE tenant_id = ? AND endpoint = ? AND idem_key = ?", status, body, tenantId, endpoint, key));
    }

    /** The request produced no answer worth replaying (nothing was charged): free the key so a retry runs again. */
    public void abandon(long tenantId, String endpoint, String key) {
        tx.executeWithoutResult(st -> jdbc.update("DELETE FROM master.billing_idempotency_keys WHERE tenant_id = ? AND endpoint = ? AND idem_key = ? "
                + "AND state = 'IN_PROGRESS'", tenantId, endpoint, key));
    }

    /** The replay store is kept 24 hours (billing.md section 1): the billing round drops what is older, for both scopes (tenant and platform admin). */
    public int purgeOld() {
        Integer n = tx.execute(st -> jdbc.update("DELETE FROM master.billing_idempotency_keys WHERE created_at < now() - interval '24 hours'"));
        return n == null ? 0 : n;
    }
}
