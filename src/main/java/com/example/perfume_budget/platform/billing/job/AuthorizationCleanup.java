package com.example.perfume_budget.platform.billing.job;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.credentials.BillingSecretCipher;
import com.example.perfume_budget.platform.billing.paystack.PaystackPlatformClient;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The authorization lifecycle of billing.md 9.5.1: a stored card token is a live credential, so it is deactivated at Paystack
 * and its ciphertext erased as soon as it is not needed: when it was REPLACED, {@code cardTokenRetentionDaysAfterEnd} days after
 * its subscription ENDED, and when its tenant was purged. Order: Paystack first, then ONE update that sets DEACTIVATED and nulls
 * the code and the fingerprint hash together; the display data and the reference stay. A failed call leaves the row untouched and
 * is retried with backoff; repeated failures raise {@code shopfi.billing.authorization.cleanup.failed} and an audit row.
 */
@Service
@NotPlanGated(reason = "platform-scope billing job: master tables and Paystack only, never a tenant schema or a gated service")
public class AuthorizationCleanup {

    private static final Logger log = LoggerFactory.getLogger(AuthorizationCleanup.class);
    static final int ALERT_AFTER_ATTEMPTS = 3;

    private record Row(long id, long tenantId, String environment, String reference, String ciphertext, int attempts, String slug) {
        @Override
        public String toString() {
            return "Row[id=" + id + "]";
        }
    }

    private final JdbcTemplate jdbc;
    private final BillingSecretCipher cipher;
    private final PaystackPlatformClient paystack;
    private final BillingAuditService audit;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;

    public AuthorizationCleanup(JdbcTemplate jdbc, BillingSecretCipher cipher, PaystackPlatformClient paystack, BillingAuditService audit,
                                MeterRegistry meters, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.paystack = paystack;
        this.audit = audit;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    /** @return how many authorizations were deactivated in this round */
    public int run(Instant now, BillingSettingsData cfg, int limit) {
        Timestamp ts = Timestamp.from(now);
        List<Row> rows = jdbc.query("SELECT a.id, a.tenant_id, a.environment, a.reference, a.authorization_code_encrypted, a.deactivation_attempts, "
                        + "t.slug FROM master.billing_authorizations a LEFT JOIN master.tenants t ON t.id = a.tenant_id "
                        + "WHERE a.authorization_code_encrypted IS NOT NULL AND a.status <> 'DEACTIVATED' "
                        + "AND (a.deactivation_next_at IS NULL OR a.deactivation_next_at <= ?) AND ("
                        + " a.status = 'REPLACED'"
                        + " OR t.id IS NULL"
                        + " OR EXISTS (SELECT 1 FROM master.tenant_subscriptions s WHERE s.tenant_id = a.tenant_id "
                        + "   AND s.lifecycle_status IN ('CANCELED','EXPIRED') AND s.updated_at <= ?::timestamptz - make_interval(days => ?))"
                        + ") ORDER BY a.id LIMIT ?",
                (rs, i) -> new Row(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getInt(6), rs.getString(7)),
                ts, ts, cfg.cardTokenRetentionDaysAfterEnd(), limit);
        int done = 0;
        for (Row r : rows) {
            if (deactivate(r, now)) {
                done++;
            }
        }
        return done;
    }

    private boolean deactivate(Row r, Instant now) {
        BillingEnvironment env = BillingEnvironment.valueOf(r.environment());
        String code;
        try {
            code = cipher.decrypt(r.ciphertext(), AuthorizationStore.aad(env, r.reference()));
        } catch (RuntimeException e) {
            return failed(r, now, "UNDECRYPTABLE");
        }
        PaystackResult<Boolean> res = paystack.deactivateAuthorization(env, code);
        if (res instanceof PaystackResult.Ok<Boolean> || res instanceof PaystackResult.Rejected<Boolean>) {
            tx.executeWithoutResult(s -> {
                int n = jdbc.update("UPDATE master.billing_authorizations SET status = 'DEACTIVATED', authorization_code_encrypted = NULL, "
                        + "signature_hmac = NULL, is_default = FALSE, deactivated_at = ?, updated_at = now() WHERE id = ? AND status <> 'DEACTIVATED'",
                        Timestamp.from(now), r.id());
                if (n == 1) {
                    audit.write(BillingActor.SYSTEM, r.tenantId(), r.slug(), "CARD_DEACTIVATED", r.reference(), null, null, Map.of("authorizationId", r.id()));
                }
            });
            meters.counter("shopfi.billing.authorization.deactivated").increment();
            return true;
        }
        return failed(r, now, res.getClass().getSimpleName());
    }

    private boolean failed(Row r, Instant now, String why) {
        int attempts = r.attempts() + 1;
        long backoff = Math.min(86_400L, 60L << Math.min(attempts, 10));
        tx.executeWithoutResult(s -> {
            jdbc.update("UPDATE master.billing_authorizations SET deactivation_attempts = ?, deactivation_next_at = ? WHERE id = ?", attempts,
                    Timestamp.from(now.plusSeconds(backoff)), r.id());
            if (attempts == ALERT_AFTER_ATTEMPTS) {
                audit.write(BillingActor.SYSTEM, r.tenantId(), r.slug(), "CARD_DEACTIVATION_FAILED", r.reference(), why, null,
                        Map.of("authorizationId", r.id(), "attempts", attempts));
            }
        });
        if (attempts >= ALERT_AFTER_ATTEMPTS) {
            meters.counter("shopfi.billing.authorization.cleanup.failed").increment();
            log.error("Card authorization {} could not be deactivated after {} attempts ({})", r.id(), attempts, why);
        }
        return false;
    }
}
