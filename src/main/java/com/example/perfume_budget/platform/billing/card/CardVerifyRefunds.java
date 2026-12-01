package com.example.perfume_budget.platform.billing.card;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.RefundApplyService;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundCommand;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundListing;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundResult;
import com.example.perfume_budget.platform.billing.paystack.PaystackPlatformClient;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The immediate refund of the card verification hold (billing.md 5.4, 6.7 item 32). The refund row (deterministic key
 * {@code sub-rf-<t|l>-<refundId>}) is inserted and committed BEFORE Paystack is called; the key goes as {@code merchant_note}
 * and the amount is ALWAYS explicit and bounded by the hold. A refund that fails (or whose outcome is unknown) leaves the row
 * PENDING; the billing round calls {@link #retryOwed} (the provider refuses a refund beyond the transaction amount, so a repeat
 * can never refund more than the hold). No invoice, receipt or credit note is ever issued for it.
 */
@Service
@NotPlanGated(reason = "platform-scope billing refund of the card verification hold: master tables and Paystack only")
public class CardVerifyRefunds {

    private static final Logger log = LoggerFactory.getLogger(CardVerifyRefunds.class);

    /** How far before the request row the listing starts (clock skew between Paystack and us; the row is committed before the call). */
    static final Duration LISTING_MARGIN = Duration.ofMinutes(10);

    private record Owed(long refundId, String environment, String paymentReference, String refundKey, long amount, Instant createdAt) {
        @Override
        public String toString() {
            return "Owed[refundId=" + refundId + "]";
        }
    }

    private final JdbcTemplate jdbc;
    private final PaystackPlatformClient paystack;
    private final RefundApplyService refundApply;
    private final BillingClock clock;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;

    public CardVerifyRefunds(JdbcTemplate jdbc, PaystackPlatformClient paystack, RefundApplyService refundApply, BillingClock clock,
                             MeterRegistry meters, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.paystack = paystack;
        this.refundApply = refundApply;
        this.clock = clock;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    /** Inserts the PENDING refund row of a CARD_VERIFY payment (caller's transaction). @return the refund id */
    @Transactional(propagation = Propagation.MANDATORY)
    public long insertOwed(long tenantId, long paymentId, BillingEnvironment env, long amountPesewas) {
        Long id = jdbc.queryForObject("SELECT nextval(pg_get_serial_sequence('master.billing_refunds', 'id'))", Long.class);
        String key = "sub-rf-" + BillingReferences.letter(env) + "-" + id;
        jdbc.update("INSERT INTO master.billing_refunds (id, tenant_id, payment_id, environment, refund_key, amount_pesewas, reason) "
                + "VALUES (?,?,?,?,?,?, 'CARD_VERIFY')", id, tenantId, paymentId, env.name(), key, amountPesewas);
        return id;
    }

    /** After the commit that inserted the row: call Paystack once; the outcome is applied from Paystack's own answer. */
    private static final String OWED = "SELECT r.id, r.environment, p.reference, r.refund_key, r.amount_pesewas, r.created_at FROM master.billing_refunds r "
            + "JOIN master.billing_payments p ON p.id = r.payment_id WHERE r.id = ?";

    private static Owed owed(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Owed(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getTimestamp(6).toInstant());
    }

    public void execute(long refundId) {
        List<Owed> rows = jdbc.query(OWED + " AND r.status = 'PENDING' AND r.reason = 'CARD_VERIFY'", (rs, i) -> owed(rs), refundId);
        rows.forEach(this::call);
    }

    /**
     * A refund that already exists at Paystack (our key as merchant_note) is only APPLIED, never requested again. BILL-07b L4b: the key is
     * looked up in the WHOLE refund listing from {@link #LISTING_MARGIN} before the request row, and the refund is requested again ONLY when
     * that listing is PROVEN complete ({@code meta.total} reached) without the key; an unavailable or unproven listing sends nothing.
     */
    private void retry(Owed o) {
        BillingEnvironment env = BillingEnvironment.valueOf(o.environment());
        Instant now = clock.now();
        Instant since = (o.createdAt().isBefore(now) ? o.createdAt() : now).minus(LISTING_MARGIN);
        if (!(paystack.listRefundsSince(env, since, null) instanceof PaystackResult.Ok<RefundListing> ok)) {
            return; // the listing is unavailable: nothing is known, nothing is sent (the next round asks again)
        }
        for (RefundResult v : ok.value().items()) {
            if (o.refundKey().equals(v.merchantNote())) {
                String event = "failed".equals(v.status()) ? "refund.failed" : "refund.processed";
                tx.executeWithoutResult(s -> refundApply.apply(env, event, v, BillingActor.SYSTEM));
                return;
            }
        }
        if (!ok.value().complete()) {
            meters.counter("shopfi.billing.card.refund.pending").increment();
            log.warn("Card verification refund {} stays PENDING (the refund listing is not proven complete)", o.refundId());
            return;
        }
        call(o);
    }

    private void call(Owed o) {
        BillingEnvironment env = BillingEnvironment.valueOf(o.environment());
        PaystackResult<RefundResult> r = paystack.refund(env, new RefundCommand(o.paymentReference(), o.amount(), o.refundKey()));
        if (r instanceof PaystackResult.Ok<RefundResult> ok) {
            RefundResult v = ok.value();
            String event = "failed".equals(v.status()) ? "refund.failed" : "refund.processed";
            tx.executeWithoutResult(s -> refundApply.apply(env, event, v, BillingActor.SYSTEM));
            return;
        }
        meters.counter("shopfi.billing.card.refund.pending").increment();
        log.warn("Card verification refund {} stays PENDING ({})", o.refundId(), r.getClass().getSimpleName());
    }

    /** The billing round: refunds of verification holds that are still owed. @return how many were attempted */
    public int retryOwed(int limit) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM master.billing_refunds WHERE status = 'PENDING' AND reason = 'CARD_VERIFY' "
                + "AND created_at < now() - interval '60 seconds' ORDER BY id LIMIT ?", Long.class, limit);
        for (Long id : ids) {
            jdbc.query(OWED, (rs, i) -> owed(rs), id).forEach(this::retry);
        }
        return ids.size();
    }
}
