package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.FailureHandler;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The audited console RELEASE of a payment held in flight (billing.md 11.10): the ONLY way a flagged (verified-mismatch) charge leaves
 * the subscription's one in-flight slot (billing.md 8.4, 21 item 44), and the way out for a charge Paystack keeps pending for ever (the
 * {@code grace-expiry-forced} case, BILL-04 L5). It is the platform's decision, taken after it looked at the payment at Paystack: it
 * makes NO provider call (a flagged charge is never retried, re-sent or re-verified by the system, and release does not weaken that).
 *
 * <p>In ONE transaction (the subscription row, then the payment row, locked): the payment becomes FAILED ({@code VERIFICATION_MISMATCH} for
 * a flagged one, {@code UNKNOWN} otherwise; the flag stays for ever), what a failed charge of its kind does is applied by
 * {@code FailureHandler} (first charge or renewal: the failure policy; a retry: the next attempt; an upgrade: the marker goes back;
 * a flagged charge schedules no automatic retry), the open reconciliation findings of its reference are resolved with the reason, and
 * {@code PAYMENT_RELEASED} is audited with the SUPER_ADMIN as actor. A LATE verified success of the same reference still settles through
 * the normal apply path (FAILED may move to SUCCESS; a flagged one stays flagged and changes no state). A younger unflagged payment is the
 * jobs' to resolve: {@code 409 PAYMENT_NOT_RELEASABLE TOO_RECENT} (24 hours).
 */
@Service
@NotPlanGated(reason = "platform-scope billing admin action: master tables only, never a tenant schema or a gated service")
public class PaymentReleaseService {

    private final BillingPaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final FailureHandler failures;
    private final BillingAuditService audit;
    private final BillingClock clock;
    private final JdbcTemplate jdbc;
    private final AdminPaymentViews views;
    private final MeterRegistry meters;

    public PaymentReleaseService(BillingPaymentRepository payments, SubscriptionRepository subscriptions, FailureHandler failures,
                                 BillingAuditService audit, BillingClock clock, JdbcTemplate jdbc, AdminPaymentViews views, MeterRegistry meters) {
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.failures = failures;
        this.audit = audit;
        this.clock = clock;
        this.jdbc = jdbc;
        this.views = views;
        this.meters = meters;
    }

    @Transactional(rollbackFor = Exception.class)
    public ConsoleViews.AdminPayment release(long paymentId, String reason, BillingActor admin) {
        Payment peek = payments.findById(paymentId).orElseThrow(BillingErrors::notFound);
        subscriptions.lock(peek.tenantId()); // lock order: the subscription row, then the payment row
        Payment p = payments.lock(peek.environment(), peek.reference()).orElseThrow(BillingErrors::notFound);
        Instant now = clock.now();
        if (p.purpose().equals("CARD_VERIFY")) {
            throw BillingErrors.paymentNotReleasable("CARD_VERIFY");
        }
        if (!p.inFlight()) {
            throw BillingErrors.paymentNotReleasable("NOT_IN_FLIGHT");
        }
        if (!SubscriptionConsoleService.releasable(p, now)) {
            throw BillingErrors.paymentNotReleasable("TOO_RECENT");
        }
        payments.markFailed(p.id(), p.flagged() ? "VERIFICATION_MISMATCH" : "UNKNOWN", now);
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", p.status());
        before.put("flagged", p.flagged());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", "FAILED");
        after.put("flagged", p.flagged());
        audit.write(admin, p.tenantId(), p.tenantSlug(), "PAYMENT_RELEASED", p.reference(), reason, before, after);
        failures.onChargeFailed(p, admin, now, !p.flagged()); // a flagged charge is never retried automatically (21 item 44)
        int resolved = jdbc.update("UPDATE master.billing_reconciliation_findings SET status = 'RESOLVED', resolved_at = now(), resolved_by = ?, "
                + "resolution = ? WHERE reference = ? AND environment = ? AND status = 'OPEN'", admin.email(), reason, p.reference(), p.environment().name());
        meters.counter("shopfi.billing.payment.released", "flagged", String.valueOf(p.flagged())).increment();
        if (resolved > 0) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("resolvedFindings", resolved);
            audit.write(admin, p.tenantId(), p.tenantSlug(), "RECONCILIATION_FINDING_RESOLVED", p.reference(), reason, null, f);
        }
        return views.find(p.id()).orElseThrow();
    }
}
