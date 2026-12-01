package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.exception.BadRequestException;
import com.example.perfume_budget.exception.ResourceNotFoundException;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.ledger.RefundApplyService;
import com.example.perfume_budget.platform.billing.member.MemberBillingGate;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.paystack.PaystackPlatformClient;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundCommand;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundResult;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Platform-initiated refunds (billing.md 6.7, 7.10, 11.6). MONEY ONLY: a refund changes no access and no state unless the same request
 * carries {@code cancelSubscription: true} (which schedules non-renewal, E9).
 *
 * <p><b>The bound is concurrency safe.</b> The request row is inserted in ONE transaction that holds the subscription row lock and the
 * payment row lock ({@code FOR UPDATE}); inside it the refundable remaining ({@code amount - COMPLETED - PENDING}) is recomputed from the
 * ledger, so two simultaneous refunds of one payment serialize and the second sees the first (the row, not memory, is the truth). A
 * PENDING request counts against the remaining; only COMPLETED and PENDING count, a FAILED one frees its amount.
 *
 * <p><b>The row exists BEFORE the provider call</b> (deterministic key {@code sub-rf-<t|l>-<refundId>} sent as {@code merchant_note}) and the
 * amount sent is ALWAYS the explicit bounded amount, never a full refund by omission (billing.md 21 items 31 and 32). The outcome is taken
 * from Paystack's own answer through {@link RefundApplyService} (the same path as the webhook and reconciliation: it matches key, reference,
 * amount, currency and environment, writes the adjustment and issues the credit note in one transaction): {@code processed} completes,
 * {@code pending} stays PENDING (finished by the {@code refund.processed} webhook or reconciliation), {@code failed} frees the amount. A
 * request that provably never reached Paystack (circuit open, no connection, keys not usable) or that Paystack refused with a 4xx is
 * FAILED at once; an unknown outcome (timeout, 5xx, rate limit) stays PENDING and is NEVER sent again by this code.
 *
 * <p><b>A FLAGGED payment</b> (a verified mismatch that never became SUCCESS locally, in flight or released: owner decision 2026-12-01,
 * BILL-06b) is refundable once a FRESH {@code verify}, made by this request before anything is written, shows Paystack holds it as a GHS
 * {@code success} of the same reference: the remaining is then computed from the VERIFIED remote amount, the window from the charge's
 * {@code created_at} (billing clock; Paystack's {@code paid_at} is recorded only), and the verification (amount, currency, customer, instants) is recorded in the {@code REFUND_REQUESTED} audit row. Nothing
 * else changes: the payment keeps its status and flag, no state moves, and nothing ever refunds automatically.
 *
 * <p><b>Once Paystack accepted the request, the answer is never an error</b> (BILL-06b L3): if applying Paystack's answer fails (for
 * example the database while issuing the credit note), the request stays PENDING and the answer is {@code 202}, which the idempotency store
 * keeps, so a retry with the same key replays it and never creates a second refund; the webhook or reconciliation finishes it.
 */
@Service
@NotPlanGated(reason = "platform-scope billing admin action: master tables and Paystack only, never a tenant schema or a gated service")
public class PlatformRefundService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PlatformRefundService.class);

    /** The answer: 200 completed or failed, 202 still pending. */
    public record Result(int status, ConsoleViews.RefundResult body) {
    }

    /** A fresh Paystack verify of a flagged payment that showed a GHS success of its reference (never printed with the customer). */
    record Verified(long amountPesewas, String currency, String customerEmail, String customerCode, Instant paidAt, Instant verifiedAt) {
        @Override
        public String toString() {
            return "Verified[amount=" + amountPesewas + " " + currency + "]";
        }
    }

    private record Prepared(long refundId, String key, Payment payment, long amount, BillingEnvironment env, boolean cancelled, Instant requestedAt) {
        @Override
        public String toString() {
            return "Prepared[refundId=" + refundId + "]";
        }
    }

    private final JdbcTemplate jdbc;
    private final BillingPaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final SubscriptionStateService state;
    private final PaystackPlatformClient paystack;
    private final RefundApplyService refundApply;
    private final BillingAuditService audit;
    private final BillingClock clock;
    private final MemberBillingGate gate;
    private final AdminPaymentViews paymentViews;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;

    public PlatformRefundService(JdbcTemplate jdbc, BillingPaymentRepository payments, SubscriptionRepository subscriptions,
                                 SubscriptionStateService state, PaystackPlatformClient paystack, RefundApplyService refundApply,
                                 BillingAuditService audit, BillingClock clock, MemberBillingGate gate, AdminPaymentViews paymentViews,
                                 BillingOutboxService outbox, NoticeVariables notices, MeterRegistry meters, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.state = state;
        this.paystack = paystack;
        this.refundApply = refundApply;
        this.audit = audit;
        this.clock = clock;
        this.gate = gate;
        this.paymentViews = paymentViews;
        this.outbox = outbox;
        this.notices = notices;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    /** The second confirmation of a large refund (7.10), part of the body validation (check order 17.1 step 4a): 400 with that field. */
    public void requireConfirmation(AdminRequests.RefundRequest r, BillingSettingsData cfg) {
        boolean needs = cfg.refundConfirmThresholdPesewas() == 0 || r.amountPesewas() > cfg.refundConfirmThresholdPesewas();
        if (needs && (r.confirmAmountPesewas() == null || r.confirmAmountPesewas() != r.amountPesewas())) {
            throw new PlanValidationException("confirmAmountPesewas", "must repeat the amount for refunds above the confirmation threshold");
        }
    }

    /**
     * The payment the refund is for ({@code 404} when unknown), read BEFORE the Idempotency-Key is taken. BILL-07c AC6 (PO decision
     * 2026-12-01): the refund of a FLAGGED payment that is not {@code SUCCESS} (11.6.1) never moves the subscription, so
     * {@code cancelSubscription: true} is body validation, {@code 400} on that field: nothing is verified, written or audited and the key
     * stays free. This read decides the flagged path of {@link #refund} too (a status never moves back to in flight from {@code SUCCESS}).
     */
    public Payment target(long paymentId, AdminRequests.RefundRequest r) {
        Payment p = payments.findById(paymentId).orElseThrow(BillingErrors::notFound);
        if (r.cancelSubscription() && p.flagged() && !p.status().equals("SUCCESS")) {
            throw new PlanValidationException("cancelSubscription",
                    "must not be true for a flagged payment: its refund never moves the subscription (cancel it with its own action)");
        }
        return p;
    }

    /** @param peek the payment from {@link #target}, read before the key was taken */
    public Result refund(Payment peek, AdminRequests.RefundRequest r, BillingActor admin) {
        long paymentId = peek.id();
        BillingSettingsData cfg = gate.require();
        requireConfirmation(r, cfg);
        Verified verified = null;
        if (peek.flagged() && !peek.status().equals("SUCCESS") && !peek.purpose().equals("CARD_VERIFY") && peek.environment() != cfg.activeEnvironment()) {
            throw BillingErrors.refundNotAllowed("WRONG_ENVIRONMENT"); // a flagged payment of the other environment is never verified
        }
        if (needsVerify(peek, cfg)) {
            requireFlaggedWindow(peek, cfg);
            verified = verifyFlagged(peek); // the provider call happens BEFORE any lock or row
        }
        Verified fresh = verified;
        Prepared prep = tx.execute(s -> prepare(peek, r, admin, cfg, fresh));
        long refundId = prep.refundId();
        PaystackResult<RefundResult> res = paystack.refund(prep.env(), new RefundCommand(prep.payment().reference(), prep.amount(), prep.key()));
        if (res instanceof PaystackResult.Ok<RefundResult> ok) {
            RefundResult v = ok.value();
            String event = "failed".equals(v.status()) ? "refund.failed" : "refund.processed";
            try {
                tx.executeWithoutResult(s -> refundApply.apply(prep.env(), event, v, admin));
            } catch (RuntimeException e) {
                // Paystack HAS the refund: the request stays PENDING (202, stored with the key) and the webhook or reconciliation applies it
                meters.counter("shopfi.billing.refund.unresolved").increment();
            }
        } else if (res instanceof PaystackResult.Unavailable<RefundResult> u && notSent(u.reason())) {
            failRequest(refundId, prep, admin, "NOT_SENT");
            throw BillingErrors.providerUnavailable();
        } else if (res instanceof PaystackResult.NotConfigured<RefundResult> || res instanceof PaystackResult.KeyRejected<RefundResult>) {
            failRequest(refundId, prep, admin, "NOT_SENT");
            throw BillingErrors.billingNotConfigured();
        } else if (res instanceof PaystackResult.Rejected<RefundResult>) {
            failRequest(refundId, prep, admin, "REJECTED"); // Paystack understood and refused: no refund exists
        } else {
            meters.counter("shopfi.billing.refund.unresolved").increment(); // unknown outcome: PENDING, never sent again from here
        }
        try {
            ConsoleViews.Refund view = refundView(refundId);
            return new Result("PENDING".equals(view.status()) ? 202 : 200, new ConsoleViews.RefundResult(view, paymentViews.find(paymentId).orElseThrow()));
        } catch (RuntimeException e) {
            if (res instanceof PaystackResult.Rejected<RefundResult>) {
                throw e; // Paystack refused it: no refund exists, an error answer (key freed) is safe
            }
            // BILL-07b QA-L1: the refund may exist at Paystack; the answer is built from the request so the key keeps it (a retry sends nothing)
            log.warn("Refund {} was sent; reading the answer failed ({}): 202 PENDING from the request", refundId, e.getClass().getSimpleName());
            return new Result(202, new ConsoleViews.RefundResult(pendingView(prep, r, admin), paymentOrNull(paymentId)));
        }
    }

    private static ConsoleViews.Refund pendingView(Prepared prep, AdminRequests.RefundRequest r, BillingActor admin) {
        return new ConsoleViews.Refund(prep.refundId(), prep.payment().id(), prep.amount(), "PENDING", r.reason(), admin.email(),
                prep.requestedAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS), null, null, null, prep.cancelled());
    }

    private ConsoleViews.AdminPayment paymentOrNull(long paymentId) {
        try {
            return paymentViews.find(paymentId).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * A flagged payment that is not SUCCESS locally is verified afresh; every refusal that needs no provider data comes first, so a card
     * hold, another environment or an unflagged failed payment never reaches Paystack.
     */
    private static boolean needsVerify(Payment p, BillingSettingsData cfg) {
        return p.flagged() && !p.status().equals("SUCCESS") && !p.purpose().equals("CARD_VERIFY") && p.environment() == cfg.activeEnvironment();
    }

    /** The window of a flagged payment, checked before its verify (and again under the lock): an expired one never reaches Paystack. */
    private void requireFlaggedWindow(Payment p, BillingSettingsData cfg) {
        if (clock.now().isAfter(p.createdAt().plus(Duration.ofDays(cfg.refundMaxDays())))) {
            throw BillingErrors.refundNotAllowed("WINDOW_EXPIRED");
        }
    }

    private Verified verifyFlagged(Payment p) {
        PaystackResult<Transaction> res = paystack.verify(p.environment(), p.reference());
        if (res instanceof PaystackResult.Ok<Transaction> ok) {
            Transaction t = ok.value();
            if ("success".equals(t.status()) && p.reference().equals(t.reference()) && "GHS".equals(t.currency()) && t.amountPesewas() > 0) {
                meters.counter("shopfi.billing.refund.flagged-verify", "outcome", "success").increment();
                return new Verified(t.amountPesewas(), t.currency(), t.customerEmail(), t.customerCode(), t.paidAt(), clock.now());
            }
            meters.counter("shopfi.billing.refund.flagged-verify", "outcome", "not-refundable").increment();
            throw BillingErrors.refundNotAllowed("PAYMENT_NOT_SUCCESSFUL");
        }
        if (res instanceof PaystackResult.NotConfigured<Transaction> || res instanceof PaystackResult.KeyRejected<Transaction>) {
            throw BillingErrors.billingNotConfigured();
        }
        if (res instanceof PaystackResult.Rejected<Transaction>) {
            meters.counter("shopfi.billing.refund.flagged-verify", "outcome", "not-refundable").increment();
            throw BillingErrors.refundNotAllowed("PAYMENT_NOT_SUCCESSFUL"); // Paystack does not know it as a transaction: nothing to refund
        }
        throw BillingErrors.providerUnavailable(); // unknown: nothing was written, the key is free, the admin tries again
    }

    private static boolean notSent(PaystackResult.Reason r) {
        return r == PaystackResult.Reason.CIRCUIT_OPEN || r == PaystackResult.Reason.BULKHEAD_FULL || r == PaystackResult.Reason.CONNECT_FAILED;
    }

    // ------------------------------------------------------------------------------------------------------------ the request row

    private Prepared prepare(Payment peek, AdminRequests.RefundRequest r, BillingActor admin, BillingSettingsData cfg, Verified verified) {
        subscriptions.lock(peek.tenantId()); // lock order: the subscription row, then the payment row (as every billing writer)
        Map<String, Object> row = jdbc.queryForMap("SELECT status, purpose, environment, amount_pesewas, paid_at, created_at, flagged, reference FROM master.billing_payments "
                + "WHERE id = ? FOR UPDATE", peek.id());
        String status = String.valueOf(row.get("status"));
        String purpose = String.valueOf(row.get("purpose"));
        BillingEnvironment env = BillingEnvironment.valueOf(String.valueOf(row.get("environment")));
        long amount = ((Number) row.get("amount_pesewas")).longValue();
        Instant paidAt = row.get("paid_at") == null ? null : ((Timestamp) row.get("paid_at")).toInstant();
        boolean viaVerify = false;
        if (!status.equals("SUCCESS")) {
            if (verified == null || !Boolean.TRUE.equals(row.get("flagged"))) {
                throw BillingErrors.refundNotAllowed("PAYMENT_NOT_SUCCESSFUL");
            }
            // a flagged payment Paystack verified as a success just now: the VERIFIED amount is what can come back; the window runs from the
            // charge's own created_at (Paystack's paid_at is another clock and is only recorded)
            viaVerify = true;
            amount = verified.amountPesewas();
            paidAt = ((Timestamp) row.get("created_at")).toInstant(); // ONE time source: the billing clock wrote it, before the money moved
        }
        if (purpose.equals("CARD_VERIFY")) {
            throw BillingErrors.refundNotAllowed("CARD_VERIFY");
        }
        Instant now = clock.now();
        if (paidAt == null || now.isAfter(paidAt.plus(Duration.ofDays(cfg.refundMaxDays())))) {
            throw BillingErrors.refundNotAllowed("WINDOW_EXPIRED");
        }
        if (env != cfg.activeEnvironment()) {
            throw BillingErrors.refundNotAllowed("WRONG_ENVIRONMENT");
        }
        long held = jdbc.queryForObject("SELECT coalesce(sum(amount_pesewas), 0) FROM master.billing_refunds WHERE payment_id = ? "
                + "AND status IN ('COMPLETED', 'PENDING')", Long.class, peek.id());
        long remaining = Math.max(0, amount - held);
        if (remaining == 0) {
            throw BillingErrors.refundNotAllowed("NOTHING_REFUNDABLE");
        }
        if (r.amountPesewas() > remaining) {
            throw BillingErrors.refundExceedsRemaining(remaining);
        }
        Long id = jdbc.queryForObject("SELECT nextval(pg_get_serial_sequence('master.billing_refunds', 'id'))", Long.class);
        String key = "sub-rf-" + BillingReferences.letter(env) + "-" + id;
        Payment p = payments.findById(peek.id()).orElseThrow();
        boolean cancelled = false;
        if (r.cancelSubscription()) {
            cancelled = state.submitIfLegal(p.tenantId(), BillingEvent.of(BillingEventType.CANCEL_REQUESTED, now), admin, p.reference(),
                    "refund with cancelSubscription: " + r.reason()).isPresent();
            if (cancelled) {
                Map<String, String> vars = new LinkedHashMap<>(notices.shop(p.tenantId()));
                outbox.enqueue(NotificationKind.CANCELLATION_SCHEDULED, "cancellation-scheduled:refund-" + id, p.tenantId(), vars);
            }
        }
        jdbc.update("INSERT INTO master.billing_refunds (id, tenant_id, payment_id, environment, refund_key, amount_pesewas, reason, requested_by_id, "
                + "requested_by_email, cancel_subscription, created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)", id, p.tenantId(), p.id(), env.name(), key,
                r.amountPesewas(), r.reason(), admin.id(), admin.email(), cancelled, Timestamp.from(now));
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("refundId", id);
        after.put("amountPesewas", r.amountPesewas());
        after.put("cancelSubscription", cancelled);
        if (viaVerify) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("amountPesewas", verified.amountPesewas());
            v.put("localAmountPesewas", ((Number) row.get("amount_pesewas")).longValue());
            v.put("currency", verified.currency());
            v.put("customerCode", verified.customerCode());
            v.put("customerMatches", verified.customerEmail() != null && verified.customerEmail().equalsIgnoreCase(p.customerEmail()));
            v.put("paidAt", verified.paidAt() == null ? null : verified.paidAt().toString());
            v.put("verifiedAt", verified.verifiedAt().toString());
            v.put("paymentStatus", status);
            after.put("verifiedAtPaystack", v);
        }
        audit.write(admin, p.tenantId(), p.tenantSlug(), "REFUND_REQUESTED", p.reference(), r.reason(), Map.of("refundedPesewas", held), after);
        return new Prepared(id, key, p, r.amountPesewas(), env, cancelled, now);
    }

    /** The request never produced a refund: FAILED frees its amount (PENDING -> FAILED is the only move the trigger allows). */
    private void failRequest(long refundId, Prepared prep, BillingActor admin, String why) {
        tx.executeWithoutResult(s -> {
            int n = jdbc.update("UPDATE master.billing_refunds SET status = 'FAILED', completed_at = ? WHERE id = ? AND status = 'PENDING'",
                    Timestamp.from(clock.now()), refundId);
            if (n == 1) {
                audit.write(admin, prep.payment().tenantId(), prep.payment().tenantSlug(), "REFUND_FAILED", prep.payment().reference(), why, null,
                        Map.of("refundId", refundId));
            }
        });
    }

    private ConsoleViews.Refund refundView(long id) {
        return jdbc.query("SELECT r.id, r.payment_id, r.amount_pesewas, r.status, r.reason, r.requested_by_email, r.created_at, r.completed_at, "
                + "(SELECT a.id FROM master.billing_adjustments a WHERE a.refund_id = r.id), "
                + "(SELECT d.id FROM master.billing_documents d JOIN master.billing_adjustments a ON a.id = d.adjustment_id WHERE a.refund_id = r.id AND d.type = 'CREDIT_NOTE'), "
                + "r.cancel_subscription FROM master.billing_refunds r WHERE r.id = ?", (rs, i) -> new ConsoleViews.Refund(rs.getLong(1), rs.getLong(2),
                rs.getLong(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getTimestamp(7).toInstant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toInstant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                (Long) rs.getObject(9), (Long) rs.getObject(10), rs.getBoolean(11)), id).stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("Not found"));
    }
}
