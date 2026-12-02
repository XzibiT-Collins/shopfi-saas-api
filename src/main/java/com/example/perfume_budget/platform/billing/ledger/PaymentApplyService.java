package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.documents.DocumentIssuer;
import com.example.perfume_budget.platform.billing.events.PaymentFailed;
import com.example.perfume_budget.platform.billing.events.PaymentSucceeded;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * THE apply path of a VERIFIED charge result (billing.md 12.5, 12.6): the webhook worker and reconciliation both call it
 * with the transaction Paystack itself reported for the reference (never with a payload). In ONE transaction that starts with
 * {@code SELECT ... FOR UPDATE} on the subscription row it checks the field rules, records the payment, advances the
 * subscription through {@link SubscriptionStateService} and publishes the payment event. Idempotent and monotonic: a SUCCESS
 * is terminal and beats a late failure; an event that is illegal for the current state changes no subscription state.
 */
@Service
public class PaymentApplyService {

    public enum Outcome { SUCCEEDED, FAILED, ALREADY_APPLIED, STILL_PENDING, VERIFY_MISMATCH, UNKNOWN_REFERENCE, FOREIGN_REFERENCE }

    private final BillingPaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final SubscriptionStateService state;
    private final BillingAuditService audit;
    private final BillingSettingsService settings;
    private final BillingClock clock;
    private final ApplicationEventPublisher events;
    private final MeterRegistry meters;
    private final FindingService findings;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final DocumentIssuer documents;
    private final FailureHandler failures;

    public PaymentApplyService(BillingPaymentRepository payments, SubscriptionRepository subscriptions, SubscriptionStateService state,
                               BillingAuditService audit, BillingSettingsService settings, BillingClock clock,
                               ApplicationEventPublisher events, MeterRegistry meters, FindingService findings, BillingOutboxService outbox,
                               NoticeVariables notices, DocumentIssuer documents, FailureHandler failures) {
        this.failures = failures;
        this.outbox = outbox;
        this.notices = notices;
        this.documents = documents;
        this.findings = findings;
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.state = state;
        this.audit = audit;
        this.settings = settings;
        this.clock = clock;
        this.events = events;
        this.meters = meters;
    }

    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Outcome applyVerifiedCharge(BillingEnvironment env, Transaction tx, BillingActor actor) {
        String reference = tx.reference();
        if (!BillingReferences.hasBillingPrefix(reference)) {
            return Outcome.FOREIGN_REFERENCE; // something else on the same Paystack account
        }
        if (!BillingReferences.matchesEnvironment(reference, env)) {
            audit.write(actor, null, null, "PAYMENT_FLAGGED", reference, "ENVIRONMENT_MISMATCH", null, null);
            meters.counter("shopfi.billing.payment.flagged", "reason", "ENVIRONMENT_MISMATCH").increment();
            return Outcome.VERIFY_MISMATCH;
        }
        Optional<Payment> peek = payments.find(env, reference);
        if (peek.isEmpty()) {
            return Outcome.UNKNOWN_REFERENCE;
        }
        // lock order: the subscription row first, then the payment row (every writer follows it: no deadlock)
        subscriptions.lock(peek.get().tenantId());
        Payment p = payments.lock(env, reference).orElseThrow();

        String mismatch = mismatch(p, tx);
        if (mismatch != null) {
            if (!p.flagged()) {
                payments.flag(p.id(), mismatch);
                notifyUnderReview(p);
                Map<String, Object> after = new LinkedHashMap<>();
                after.put("flagReason", mismatch);
                audit.write(actor, p.tenantId(), p.tenantSlug(), "PAYMENT_FLAGGED", reference, mismatch, null, after);
            }
            meters.counter("shopfi.billing.payment.flagged", "reason", mismatch).increment();
            return Outcome.VERIFY_MISMATCH;
        }
        Instant now = clock.now();
        String status = tx.status() == null ? "" : tx.status();
        if (status.equals("success")) {
            if (p.status().equals("SUCCESS")) {
                return Outcome.ALREADY_APPLIED;
            }
            payments.markSuccess(p.id(), tx.id(), tx.paidAt(), now);
            audit.write(actor, p.tenantId(), p.tenantSlug(), "PAYMENT_SUCCEEDED", reference, null,
                    Map.of("status", p.status()), Map.of("status", "SUCCESS"));
            advanceOnSuccess(p, actor, now);
            events.publishEvent(new PaymentSucceeded(p.id(), p.tenantId(), reference, p.purpose(), p.amountPesewas()));
            documents.issueForPayment(p.id()); // BILL-05: invoice + receipt in THIS transaction, after the payment settled (billing.md 10.1)
            return Outcome.SUCCEEDED;
        }
        if (status.equals("failed") || status.equals("abandoned") || status.equals("reversed")) {
            if (p.status().equals("SUCCESS") || p.status().equals("FAILED")) {
                return Outcome.ALREADY_APPLIED; // SUCCESS is terminal and beats a late FAILED
            }
            payments.markFailed(p.id(), "DECLINED", now);
            audit.write(actor, p.tenantId(), p.tenantSlug(), "PAYMENT_FAILED", reference, null,
                    Map.of("status", p.status()), Map.of("status", "FAILED"));
            advanceOnFailure(p, actor, now);
            events.publishEvent(new PaymentFailed(p.id(), p.tenantId(), reference, p.purpose(), "DECLINED"));
            return Outcome.FAILED;
        }
        return Outcome.STILL_PENDING; // pending / ongoing at Paystack: the caller retries later
    }

    /**
     * A charge the provider REFUSED (for example a 400) AND whose reference Paystack does not know: verified by the caller with
     * {@code verify} (404), because a refusal alone never proves failure (billing.md 21 item 30, an earlier attempt may have
     * succeeded). Marks an in-flight payment FAILED and hands the failure to the state machine exactly like a verified decline.
     */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Outcome applyRejectedCharge(BillingEnvironment env, String reference, BillingActor actor) {
        Optional<Payment> peek = payments.find(env, reference);
        if (peek.isEmpty()) {
            return Outcome.UNKNOWN_REFERENCE;
        }
        subscriptions.lock(peek.get().tenantId());
        Payment p = payments.lock(env, reference).orElseThrow();
        if (!p.inFlight()) {
            return Outcome.ALREADY_APPLIED;
        }
        Instant now = clock.now();
        payments.markFailed(p.id(), "REJECTED", now);
        audit.write(actor, p.tenantId(), p.tenantSlug(), "PAYMENT_FAILED", reference, "REJECTED",
                Map.of("status", p.status()), Map.of("status", "FAILED"));
        advanceOnFailure(p, actor, now);
        events.publishEvent(new PaymentFailed(p.id(), p.tenantId(), reference, p.purpose(), "REJECTED"));
        return Outcome.FAILED;
    }

    private static String mismatch(Payment p, Transaction tx) {
        if (tx.amountPesewas() != p.amountPesewas()) {
            return "AMOUNT_MISMATCH";
        }
        if (!"GHS".equals(tx.currency())) {
            return "CURRENCY_MISMATCH";
        }
        if (tx.customerEmail() == null || !tx.customerEmail().equalsIgnoreCase(p.customerEmail())) {
            return "CUSTOMER_MISMATCH";
        }
        return null;
    }

    private void advanceOnSuccess(Payment p, BillingActor actor, Instant now) {
        var sub = subscriptions.find(p.tenantId());
        if (sub.isEmpty()) {
            return;
        }
        SubState s = sub.get();
        if (p.purpose().equals("UPGRADE")) {
            applyUpgradeSuccess(p, s, actor, now);
            return;
        }
        String kind = BillingReferences.parse(p.reference()).map(BillingReferences.Parsed::kind).orElse("");
        SettlementDecision.Result d = SettlementDecision.decide(s, p.purpose(), kind, p.environment().name(), p.periodStart());
        if (d.flagReason() != null) {
            flagSettled(p, d.flagReason(), actor);
            return;
        }
        if (d.event() == null) {
            return;
        }
        BillingEvent e = BillingEvent.of(d.event(), now).withPeriod(p.periodStart(), p.periodEnd()).withNextBillingAt(p.periodEnd());
        if (d.event() == BillingEventType.RESUBSCRIBED || d.event() == BillingEventType.FIRST_PAYMENT_SUCCEEDED) {
            // a new subscription or a store's first payment (7.13): the plan, interval and price the charge was made for
            PlanSnapshot snap = payments.snapshot(p.id()).orElse(null);
            if (snap != null) {
                e = e.withPlan(snap.planId(), snap.interval()).withLockedPrice(snap.pricePesewas());
            }
            e = e.withEnvironment(p.environment().name());
        }
        if (d.event() == BillingEventType.PAYMENT_SETTLED && s.mode() == com.example.perfume_budget.platform.billing.state.BillingMode.MANUAL) {
            // a NO_CARD grace paid by a card added during it: the subscription becomes a billed one (8.7)
            e = e.withEnvironment(p.environment().name());
            Long price = payments.snapshot(p.id()).map(PlanSnapshot::pricePesewas).orElse(null);
            if (price != null) {
                e = e.withLockedPrice(price);
            }
        }
        if (state.submitIfLegal(p.tenantId(), e, actor, p.reference(), null).isEmpty()) {
            flagSettled(p, SettlementDecision.STATE_MISMATCH, actor); // the table refused the event: still never silent
            return;
        }
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(p.tenantId()));
        vars.put("amount", NoticeVariables.amount(p.amountPesewas()));
        payments.snapshot(p.id()).ifPresent(snap -> vars.put("planName", snap.name()));
        outbox.enqueue(NotificationKind.PAYMENT_SUCCEEDED, "payment-succeeded:" + p.id(), p.tenantId(), vars);
        if (d.event() == BillingEventType.PAYMENT_SETTLED) { // access returns to FULL in the same transaction (8.5)
            outbox.enqueue(NotificationKind.ACCESS_RESTORED, "access-restored:" + p.tenantId() + ":" + p.id(), p.tenantId(), vars);
        }
    }

    /**
     * A verified upgrade charge (billing.md 7.6): E14 with the plan, interval and price the payment row snapshotted BEFORE the
     * charge (never the live catalog, never the request), or a flag when the subscription no longer fits.
     */
    private void applyUpgradeSuccess(Payment p, SubState s, BillingActor actor, Instant now) {
        PlanSnapshot snap = payments.snapshot(p.id()).orElse(null);
        SettlementDecision.Result d = SettlementDecision.decideUpgrade(s, p.environment().name(), p.periodStart(), snap,
                payments.otherInFlight(p.tenantId(), p.id()));
        if (d.flagReason() != null) {
            flagSettled(p, d.flagReason(), actor);
            return;
        }
        BillingEvent e = BillingEvent.of(d.event(), now).withPlan(snap.planId(), snap.interval()).withLockedPrice(snap.pricePesewas());
        if (state.submitIfLegalAs(p.tenantId(), e, actor, p.reference(), null, "PLAN_UPGRADED").isEmpty()) {
            flagSettled(p, SettlementDecision.STATE_MISMATCH, actor); // the table refused the event: still never silent
            return;
        }
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(p.tenantId()));
        vars.put("planName", snap.name());
        vars.put("amount", NoticeVariables.amount(p.amountPesewas()));
        outbox.enqueue(NotificationKind.UPGRADE_APPLIED, "upgrade-applied:" + p.id(), p.tenantId(), vars);
    }

    /** The money was taken but nothing may change: flag (once), audit with the REAL reason, meter, and a finding for refund review. */
    private void flagSettled(Payment p, String why, BillingActor actor) {
        int changed = payments.flag(p.id(), why);
        meters.counter("shopfi.billing.payment.flagged", "reason", why).increment();
        if (changed == 0) {
            return; // already flagged (with its own reason): the audit must not claim another one
        }
        audit.write(actor, p.tenantId(), p.tenantSlug(), "PAYMENT_FLAGGED", p.reference(), why, null, Map.of("flagReason", why));
        notifyUnderReview(p);
        findings.raise(p.environment(), "STATUS_MISMATCH", p.reference(), "settled-nothing:" + why, p.tenantId(), p.tenantSlug(),
                "SUCCESS", p.amountPesewas(), "success", p.amountPesewas(), null);
    }

    /**
     * The member is told once, at once, that a payment is under review (billing.md 16.2, 17.3): an e-mail through the outbox (kind
     * PAYMENT_FAILED, the variant marked {@code underReview}, dedupe key per payment so a replay sends nothing more) and the in-app banner
     * PAYMENT_UNDER_REVIEW. Call it ONLY where the flag was newly set; allow-listed variables only, no reason, no provider data.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void notifyUnderReview(Payment p) {
        if (p.purpose().equals("CARD_VERIFY")) {
            return;
        }
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(p.tenantId()));
        vars.put("amount", NoticeVariables.amount(p.amountPesewas()));
        vars.put("underReview", "true");
        vars.put("billingUrl", "/admin/settings/billing");
        outbox.enqueue(NotificationKind.PAYMENT_FAILED, "payment-under-review:" + p.id(), p.tenantId(), vars);
    }

    private void advanceOnFailure(Payment p, BillingActor actor, Instant now) {
        failures.onChargeFailed(p, actor, now);
    }
}
