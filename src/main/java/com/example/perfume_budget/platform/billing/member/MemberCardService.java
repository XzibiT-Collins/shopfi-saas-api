package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.BillingProperties;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.card.CardSetupService;
import com.example.perfume_budget.platform.billing.card.CardVerifyRefunds;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.FindingService;
import com.example.perfume_budget.platform.billing.ledger.PaymentApplyService;
import com.example.perfume_budget.platform.billing.member.MemberViews.Card;
import com.example.perfume_budget.platform.billing.member.MemberViews.CardCheckout;
import com.example.perfume_budget.platform.billing.member.MemberViews.CardVerifyResult;
import com.example.perfume_budget.platform.billing.member.MemberViews.CardView;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Authorization;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.InitializeCommand;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.InitializeResult;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction;
import com.example.perfume_budget.platform.billing.paystack.PaystackPlatformClient;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog;
import com.example.perfume_budget.tenancy.TenantLinkBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Card management by the tenant OWNER (billing.md 9.5, 9.5.1, FR-07): the display data of the default card, a hosted checkout to add
 * or replace it, and the server-side verification that stores the new authorization. The browser never sends card data to this
 * server (S1); the callback URL is built from the tenant RECORD, never from {@code Host} or any request value, so it cannot become
 * an open redirect; the {@code authorization_url} Paystack returns must start with {@code checkout.paystack.com} (the client
 * checks). A verify accepts only a reference THIS tenant initialized (another tenant's reference is a 404), applies the same
 * acceptance rules as the signup card step (success, amount, GHS, reusable, a recurring channel, customer = the owner e-mail),
 * keeps ONE default active card (the old one becomes REPLACED; its code is deactivated and erased by the billing round, 9.5.1),
 * refunds the verification hold, and converts a MANUAL trial to PAYSTACK mode keeping its trial end (E19).
 */
@Service
@NotPlanGated(reason = "member billing: master tables and Paystack only, never plan-gated and answered while READ_ONLY (billing.md 17.2)")
public class MemberCardService {

    private static final Duration CHECKOUT_TTL = Duration.ofMinutes(30);
    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";

    private final MemberBillingGate gate;
    private final BillingSettingsService settings;
    private final AuthorizationStore authorizations;
    private final PaystackPlatformClient paystack;
    private final CardSetupService cardRules;
    private final PaymentApplyService paymentApply;
    private final BillingPaymentRepository payments;
    private final CardVerifyRefunds refunds;
    private final FindingService findings;
    private final SubscriptionStateService state;
    private final SubscriptionRepository subscriptions;
    private final BillingAuditService audit;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final MemberSummaryService summaries;
    private final MemberRecoveryService recovery;
    private final BillingPlanCatalog catalog;
    private final TenantLinkBuilder links;
    private final BillingProperties props;
    private final BillingClock clock;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();

    public MemberCardService(MemberBillingGate gate, BillingSettingsService settings, AuthorizationStore authorizations,
                             PaystackPlatformClient paystack, CardSetupService cardRules, PaymentApplyService paymentApply,
                             BillingPaymentRepository payments, CardVerifyRefunds refunds, FindingService findings,
                             SubscriptionStateService state, SubscriptionRepository subscriptions, BillingAuditService audit,
                             BillingOutboxService outbox, NoticeVariables notices, MemberSummaryService summaries, MemberRecoveryService recovery, BillingPlanCatalog catalog,
                             TenantLinkBuilder links, BillingProperties props, BillingClock clock, JdbcTemplate jdbc, MeterRegistry meters,
                             PlatformTransactionManager txManager) {
        this.gate = gate;
        this.settings = settings;
        this.authorizations = authorizations;
        this.paystack = paystack;
        this.cardRules = cardRules;
        this.paymentApply = paymentApply;
        this.payments = payments;
        this.refunds = refunds;
        this.findings = findings;
        this.state = state;
        this.subscriptions = subscriptions;
        this.audit = audit;
        this.outbox = outbox;
        this.notices = notices;
        this.summaries = summaries;
        this.recovery = recovery;
        this.catalog = catalog;
        this.links = links;
        this.props = props;
        this.clock = clock;
        this.jdbc = jdbc;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    /** {@code GET /card}: the default card's display data (never the authorization) and the billing mode. */
    public CardView view(MemberCaller.Caller caller) {
        BillingSettingsData cfg = settings.current();
        Optional<SubState> sub = subscriptions.find(caller.tenantId());
        BillingEnvironment env = sub.map(SubState::environment).filter(e -> e != null).map(BillingEnvironment::valueOf).orElse(cfg.activeEnvironment());
        Card card = authorizations.defaultCard(caller.tenantId(), env).map(c -> MemberSummaryService.card(c, clock.now())).orElse(null);
        return new CardView(card, sub.map(s -> s.mode().name()).orElse(BillingMode.MANUAL.name()));
    }

    // ------------------------------------------------------------------------------------------------------ initialize

    public CardCheckout initialize(MemberCaller.Caller caller) {
        BillingSettingsData cfg = gate.require();
        BillingEnvironment env = cfg.activeEnvironment();
        String ownerEmail = jdbc.queryForObject("SELECT owner_email FROM master.tenants WHERE id = ?", String.class, caller.tenantId());
        String reference = "sub-card-" + BillingReferences.letter(env) + "-" + randomRef(24);
        // the origin of the callback is the TENANT RECORD's (platform subdomain or verified custom domain), never a request header
        String origin = links.origin(caller.slug()).orElse(props.callbackBaseUrl());
        InitializeCommand cmd = new InitializeCommand(ownerEmail, cfg.cardVerificationAmountPesewas(), reference,
                Map.of("kind", "card_update", "tenantId", String.valueOf(caller.tenantId())), origin + "/admin/settings/billing/card-callback");
        PaystackResult<InitializeResult> res = paystack.initialize(env, cmd, origin);
        if (res instanceof PaystackResult.Ok<InitializeResult> ok) {
            Instant expires = clock.now().plus(CHECKOUT_TTL).truncatedTo(ChronoUnit.SECONDS);
            tx.executeWithoutResult(st -> jdbc.update("INSERT INTO master.billing_card_checkouts (reference, tenant_id, environment, expires_at) "
                    + "VALUES (?,?,?,?)", reference, caller.tenantId(), env.name(), Timestamp.from(expires)));
            return new CardCheckout(ok.value().authorizationUrl(), reference, cfg.cardVerificationAmountPesewas(), "GHS", expires);
        }
        meters.counter("shopfi.billing.card.initialize.failed", "result", res.getClass().getSimpleName()).increment();
        if (res instanceof PaystackResult.NotConfigured<InitializeResult> || res instanceof PaystackResult.KeyRejected<InitializeResult>) {
            throw BillingErrors.billingNotConfigured();
        }
        throw BillingErrors.providerUnavailable();
    }

    // ------------------------------------------------------------------------------------------------------ verify

    private record Checkout(BillingEnvironment env, boolean consumed, Instant expiresAt) {
    }

    public CardVerifyResult verify(MemberCaller.Caller caller, String reference) {
        BillingSettingsData cfg = gate.require();
        Checkout co = jdbc.query("SELECT environment, consumed_at, expires_at FROM master.billing_card_checkouts WHERE reference = ? AND tenant_id = ?",
                rs -> rs.next() ? new Checkout(BillingEnvironment.valueOf(rs.getString(1)), rs.getTimestamp(2) != null, rs.getTimestamp(3).toInstant()) : null,
                reference, caller.tenantId());
        if (co == null || co.env() != cfg.activeEnvironment() || !clock.now().isBefore(co.expiresAt())) {
            throw BillingErrors.notFound(); // not this tenant's, another environment, or expired: one uniform 404
        }
        String ownerEmail = jdbc.queryForObject("SELECT owner_email FROM master.tenants WHERE id = ?", String.class, caller.tenantId());
        if (co.consumed()) { // the same reference again: the same result, no side effect
            return replay(caller, reference, co.env());
        }
        Long inFlight = recovery.inFlightWhilePastDue(caller.tenantId());
        if (inFlight != null) {
            throw BillingErrors.paymentPending(inFlight, payments); // a charge is already in flight: the card is not replaced under it (8.6)
        }
        PaystackResult<Transaction> res = paystack.verify(co.env(), reference);
        if (res instanceof PaystackResult.NotConfigured<Transaction> || res instanceof PaystackResult.KeyRejected<Transaction>) {
            throw BillingErrors.billingNotConfigured();
        }
        if (res instanceof PaystackResult.Unavailable<Transaction> || res instanceof PaystackResult.UnknownOutcome<Transaction>) {
            throw BillingErrors.providerUnavailable(); // verify is repeatable: the checkout row stays usable
        }
        if (!(res instanceof PaystackResult.Ok<Transaction> ok) || ok.value() == null) {
            throw failed("UNKNOWN");
        }
        Transaction t = ok.value();
        String bad = cardRules.rejection(t, reference, ownerEmail, cfg);
        if (bad != null) {
            if ("success".equals(t.status())) {
                recordHeldMoney(caller, co.env(), t, cfg, bad, ownerEmail);
            }
            throw failed(bad);
        }
        record Done(long authId, Long refundId) {
        }
        Done done = tx.execute(st -> {
            subscriptions.lock(caller.tenantId()); // serialises with every other billing write of the tenant
            Optional<AuthorizationStore.CardView> previous = authorizations.defaultCard(caller.tenantId(), co.env());
            Authorization a = t.authorization();
            long authId = authorizations.storeDefault(caller.tenantId(), co.env(), reference, a);
            long paymentId = payments.find(co.env(), reference).map(p -> p.id()).orElseGet(() -> payments.insertInitiated(caller.tenantId(),
                    caller.slug(), ownerEmail, co.env(), reference, "CARD_VERIFY", cfg.cardVerificationAmountPesewas(), 1, ownerEmail, null, null));
            paymentApply.applyVerifiedCharge(co.env(), t, caller.actor());
            long refundId = refunds.insertOwed(caller.tenantId(), paymentId, co.env(), cfg.cardVerificationAmountPesewas());
            jdbc.update("UPDATE master.billing_card_checkouts SET consumed_at = now() WHERE reference = ?", reference);
            AuthorizationStore.CardView now = authorizations.byId(authId).orElseThrow();
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("brand", now.brand());
            after.put("last4", now.last4());
            after.put("expMonth", now.expMonth());
            after.put("expYear", now.expYear());
            Map<String, Object> before = previous.map(p -> {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("brand", p.brand());
                m.put("last4", p.last4());
                return m;
            }).orElse(null);
            audit.write(caller.actor(), caller.tenantId(), caller.slug(), previous.isPresent() ? "CARD_REPLACED" : "CARD_AUTHORIZED", reference, null,
                    before, after);
            if (previous.isPresent()) {
                Map<String, String> vars = new LinkedHashMap<>(notices.shop(caller.tenantId()));
                vars.put("cardBrand", String.valueOf(now.brand()));
                vars.put("cardLast4", String.valueOf(now.last4()));
                outbox.enqueue(NotificationKind.CARD_UPDATED, "card-updated:" + authId, caller.tenantId(), vars);
            }
            convertManualTrial(caller, co.env());
            return new Done(authId, refundId);
        });
        refunds.execute(done.refundId()); // after the commit; a failure leaves the owed row for the billing round
        // the hold's refund is requested at once and confirmed by Paystack's refund.processed (PENDING until then, and the billing round
        // re-sends an owed one): it is "refunded" unless Paystack failed it
        boolean refunded = !"FAILED".equals(jdbc.queryForObject("SELECT status FROM master.billing_refunds WHERE id = ?", String.class, done.refundId()));
        meters.counter("shopfi.billing.card.member.accepted").increment();
        Card card = MemberSummaryService.card(authorizations.byId(done.authId()).orElseThrow(), clock.now());
        MemberViews.PaymentView retry = null;
        try { // 8.6: while PAST_DUE the new card is charged ONCE now (the next attempt number; never while one is in flight)
            retry = recovery.attemptAfterCardUpdate(caller, cfg);
        } catch (ApiCodeException e) {
            // an in-flight charge that appeared after the check above: the card is stored, no attempt is started
        }
        return new CardVerifyResult(card, refunded, retry, summaries.full(caller.tenantId()));
    }

    /**
     * E19 (billing.md 7.12): a MANUAL TRIALING tenant that verifies a card becomes PAYSTACK mode with its CURRENT trial end kept
     * (it is charged at that date). The environment, the price lock (the plan's current monthly price) and {@code next_billing_at}
     * are set so the trial-end job can charge it; a MANUAL ACTIVE tenant is not converted here (it subscribes, 7.5).
     */
    private void convertManualTrial(MemberCaller.Caller caller, BillingEnvironment env) {
        SubState cur = subscriptions.lock(caller.tenantId()).orElse(null);
        long planId;
        Instant trialEnds;
        BillingInterval interval;
        if (cur == null) { // a legacy tenant without a row: its MANUAL projection (the state service materialises the row on the event)
            Map<String, Object> t = jdbc.queryForMap("SELECT plan_id, subscription_status, trial_ends_at FROM master.tenants WHERE id = ?", caller.tenantId());
            if (!"TRIALING".equals(String.valueOf(t.get("subscription_status"))) || t.get("trial_ends_at") == null) {
                return;
            }
            planId = ((Number) t.get("plan_id")).longValue();
            trialEnds = ((Timestamp) t.get("trial_ends_at")).toInstant();
            interval = BillingInterval.MONTHLY;
        } else {
            if (cur.mode() != BillingMode.MANUAL || cur.lifecycle() != LifecycleStatus.TRIALING || cur.trialEndsAt() == null) {
                return;
            }
            planId = cur.planId();
            trialEnds = cur.trialEndsAt();
            interval = cur.interval();
        }
        long price = catalog.find(planId).orElseThrow().price(interval);
        state.submit(caller.tenantId(), BillingEvent.of(BillingEventType.CARD_ATTACHED, clock.now()).withEnvironment(env.name())
                .withLockedPrice(price).withNextBillingAt(trialEnds), caller.actor(), null, "card added by a MANUAL trial: converted to PAYSTACK mode");
    }

    private MemberViews.CardVerifyResult replay(MemberCaller.Caller caller, String reference, BillingEnvironment env) {
        long authId = jdbc.query("SELECT id FROM master.billing_authorizations WHERE tenant_id = ? AND environment = ? AND reference = ?",
                rs -> rs.next() ? rs.getLong(1) : -1L, caller.tenantId(), env.name(), reference);
        AuthorizationStore.CardView card = authorizations.byId(authId).orElseThrow(BillingErrors::notFound);
        boolean refunded = Boolean.TRUE.equals(jdbc.query("SELECT bool_or(r.status <> 'FAILED') FROM master.billing_refunds r JOIN master.billing_payments p "
                + "ON p.id = r.payment_id WHERE p.environment = ? AND p.reference = ? AND p.tenant_id = ?", rs -> rs.next() ? rs.getBoolean(1) : false,
                env.name(), reference, caller.tenantId()));
        return new CardVerifyResult(MemberSummaryService.card(card, clock.now()), refunded, null, summaries.full(caller.tenantId()));
    }

    /**
     * Money was taken (status success) but the card is refused: the hold is recorded (a mismatch flags the row and raises a
     * finding) and, when it is exactly the hold, refunded at once. Nothing else is stored: no card is kept.
     */
    private void recordHeldMoney(MemberCaller.Caller caller, BillingEnvironment env, Transaction t, BillingSettingsData cfg, String why, String ownerEmail) {
        Long refundId = tx.execute(st -> {
            if (payments.find(env, t.reference()).isPresent()) {
                return null;
            }
            long paymentId = payments.insertInitiated(caller.tenantId(), caller.slug(), ownerEmail, env, t.reference(), "CARD_VERIFY",
                    cfg.cardVerificationAmountPesewas(), 1, ownerEmail, null, null);
            paymentApply.applyVerifiedCharge(env, t, caller.actor());
            boolean exact = t.amountPesewas() == cfg.cardVerificationAmountPesewas() && "GHS".equals(t.currency());
            if (!exact || why.equals("AMOUNT_MISMATCH") || why.equals("EMAIL_MISMATCH")) {
                findings.raise(env, "STATUS_MISMATCH", t.reference(), "card-hold:" + why, caller.tenantId(), caller.slug(), "SUCCESS",
                        cfg.cardVerificationAmountPesewas(), "success", t.amountPesewas(), null);
                return null; // ops decides; never an automatic refund of an amount we did not ask for
            }
            return refunds.insertOwed(caller.tenantId(), paymentId, env, cfg.cardVerificationAmountPesewas());
        });
        if (refundId != null) {
            refunds.execute(refundId);
        }
    }

    private static ApiCodeException failed(String reason) {
        return new ApiCodeException(HttpStatus.BAD_REQUEST, CardSetupService.CODE_CARD_AUTH_FAILED, CardSetupService.CARD_FAILED_MESSAGE,
                Map.of("retryAllowed", true, "reason", reason));
    }

    private String randomRef(int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            b.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return b.toString();
    }
}
