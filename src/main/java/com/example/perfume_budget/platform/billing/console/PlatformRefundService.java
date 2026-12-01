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
 */
@Service
@NotPlanGated(reason = "platform-scope billing admin action: master tables and Paystack only, never a tenant schema or a gated service")
public class PlatformRefundService {

    /** The answer: 200 completed or failed, 202 still pending. */
    public record Result(int status, ConsoleViews.RefundResult body) {
    }

    private record Prepared(long refundId, String key, Payment payment, long amount, BillingEnvironment env) {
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

    public Result refund(long paymentId, AdminRequests.RefundRequest r, BillingActor admin) {
        Payment peek = payments.findById(paymentId).orElseThrow(BillingErrors::notFound);
        BillingSettingsData cfg = gate.require();
        requireConfirmation(r, cfg);
        Prepared prep = tx.execute(s -> prepare(peek, r, admin, cfg));
        long refundId = prep.refundId();
        PaystackResult<RefundResult> res = paystack.refund(prep.env(), new RefundCommand(prep.payment().reference(), prep.amount(), prep.key()));
        if (res instanceof PaystackResult.Ok<RefundResult> ok) {
            RefundResult v = ok.value();
            String event = "failed".equals(v.status()) ? "refund.failed" : "refund.processed";
            tx.executeWithoutResult(s -> refundApply.apply(prep.env(), event, v, admin));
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
        ConsoleViews.Refund view = refundView(refundId);
        return new Result("PENDING".equals(view.status()) ? 202 : 200, new ConsoleViews.RefundResult(view, paymentViews.find(paymentId).orElseThrow()));
    }

    private static boolean notSent(PaystackResult.Reason r) {
        return r == PaystackResult.Reason.CIRCUIT_OPEN || r == PaystackResult.Reason.BULKHEAD_FULL || r == PaystackResult.Reason.CONNECT_FAILED;
    }

    // ------------------------------------------------------------------------------------------------------------ the request row

    private Prepared prepare(Payment peek, AdminRequests.RefundRequest r, BillingActor admin, BillingSettingsData cfg) {
        subscriptions.lock(peek.tenantId()); // lock order: the subscription row, then the payment row (as every billing writer)
        Map<String, Object> row = jdbc.queryForMap("SELECT status, purpose, environment, amount_pesewas, paid_at, reference FROM master.billing_payments "
                + "WHERE id = ? FOR UPDATE", peek.id());
        String status = String.valueOf(row.get("status"));
        String purpose = String.valueOf(row.get("purpose"));
        BillingEnvironment env = BillingEnvironment.valueOf(String.valueOf(row.get("environment")));
        long amount = ((Number) row.get("amount_pesewas")).longValue();
        Instant paidAt = row.get("paid_at") == null ? null : ((Timestamp) row.get("paid_at")).toInstant();
        if (!status.equals("SUCCESS")) {
            throw BillingErrors.refundNotAllowed("PAYMENT_NOT_SUCCESSFUL");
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
        audit.write(admin, p.tenantId(), p.tenantSlug(), "REFUND_REQUESTED", p.reference(), r.reason(), Map.of("refundedPesewas", held), after);
        return new Prepared(id, key, p, r.amountPesewas(), env);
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
