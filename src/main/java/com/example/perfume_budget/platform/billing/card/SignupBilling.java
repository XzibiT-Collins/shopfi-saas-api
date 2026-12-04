package com.example.perfume_budget.platform.billing.card;

import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.credentials.BillingCredentialRepository;
import com.example.perfume_budget.platform.billing.credentials.CredentialStatus;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import com.example.perfume_budget.entitlement.NotPlanGated;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The signup side of billing (billing.md 5.1, 5.5, 5.7): decides whether the card step applies, opens it at the OTP verify
 * (fresh single-use token, stored as SHA-256), and creates the subscription in the transaction in which provisioning completes.
 * PLATFORM scope, never plan-gated (onboarding is never gated).
 */
@Service
@NotPlanGated(reason = "signup billing: master tables only, runs inside the platform onboarding and provisioning flows")
public class SignupBilling {

    public static final Duration TOKEN_TTL = Duration.ofMinutes(30);

    /** What the card step shows (from the server only). */
    public record Plan(String code, String name) {
    }

    /**
     * PLAN-07a: {@code firstPaymentRequired} is true when {@code trialDays} is 0 (the plan has no trial, or the owner e-mail already
     * had one) and the plan is not free: the store is created LOCKED and opens when the member pays {@code firstChargePesewas}
     * (billing.md 5.2, 7.13).
     */
    public record CardSetupView(Plan plan, String interval, boolean trialEligible, int trialDays, Instant trialEndsAtEstimate, long firstChargePesewas,
                                long verificationAmountPesewas, String currency, boolean firstPaymentRequired) {
    }

    /** {@code plainToken} is shown exactly once, in the verify response. */
    public record Opened(String plainToken, Instant expiresAt, CardSetupView view) {
        @Override
        public String toString() {
            return "Opened[expiresAt=" + expiresAt + "]";
        }
    }

    /** The signup's plan (PLAN-08h: the chosen one) and the interval chosen at signup; {@link #price} is the catalog price for it. */
    private record PlanRow(String code, String name, int trialDays, long monthlyPricePesewas, int annualDiscountPercent,
                           BillingInterval interval) {
        long price() {
            return interval == BillingInterval.ANNUAL
                    ? com.example.perfume_budget.platform.plan.PlanPricing.derive(monthlyPricePesewas, annualDiscountPercent).annualPricePesewas()
                    : monthlyPricePesewas;
        }
    }

    private final BillingSettingsService settings;
    private final BillingCredentialRepository credentials;
    private final CardHasher hasher;
    private final CardSetupRepository setups;
    private final CardStepLimits limits;
    private final TrialMarks marks;
    private final AuthorizationStore authorizations;
    private final SubscriptionStateService state;
    private final BillingOutboxService outbox;
    private final BillingClock clock;
    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();

    public SignupBilling(BillingSettingsService settings, BillingCredentialRepository credentials, CardHasher hasher,
                         CardSetupRepository setups, CardStepLimits limits, TrialMarks marks, AuthorizationStore authorizations,
                         SubscriptionStateService state, BillingOutboxService outbox, BillingClock clock, JdbcTemplate jdbc) {
        this.settings = settings;
        this.credentials = credentials;
        this.hasher = hasher;
        this.setups = setups;
        this.limits = limits;
        this.marks = marks;
        this.authorizations = authorizations;
        this.state = state;
        this.outbox = outbox;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    /** {@code billingEnabled AND cardRequiredAtSignup AND the active environment's credentials VERIFIED} (5.1). */
    @Transactional(propagation = Propagation.SUPPORTS)
    public boolean cardStepApplies() {
        BillingSettingsData cfg = settings.current();
        return cardStepApplies(cfg);
    }

    public boolean cardStepApplies(BillingSettingsData cfg) {
        return cfg.billingEnabled() && cfg.cardRequiredAtSignup() && hasher.available()
                && credentials.findById(cfg.activeEnvironment()).map(c -> c.getStatus() == CredentialStatus.VERIFIED).orElse(false);
    }

    /**
     * The public plans envelope flag: true only when the card step would apply to a signup now. Sign-up starts on the default
     * sign-up plan, so a free default plan without a trial (PLAN-08d: nothing to pay, no card step) answers false.
     */
    public boolean cardRequiredNow() {
        if (!cardStepApplies()) {
            return false;
        }
        List<Boolean> free = jdbc.query("SELECT trial_days = 0 AND monthly_price_pesewas <= 0 FROM master.plans WHERE is_default_for_signup",
                (rs, i) -> rs.getBoolean(1));
        return free.isEmpty() || !free.get(0);
    }

    /** PLAN-08d (owner decision 2026-12-02): a free plan without a trial has nothing to pay, so it never has a card step. */
    private static boolean freeWithoutTrial(PlanRow plan) {
        return plan.trialDays() == 0 && plan.monthlyPricePesewas() <= 0;
    }

    /**
     * Opens (or reopens) the card step of a signup whose OTP was just accepted. Empty when a card is already on file (the
     * retry of a failed provisioning skips the card step) or the step does not apply. Joins the caller's transaction.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public Optional<Opened> open(long tenantId, String ownerEmail) {
        Optional<CardSetupRepository.Setup> existing = setups.lockByTenant(tenantId);
        if (existing.isPresent() && !existing.get().awaiting()
                && authorizations.byId(existing.get().authorizationId() == null ? -1 : existing.get().authorizationId()).isPresent()) {
            return Optional.empty(); // card kept: provisioning goes straight on
        }
        BillingSettingsData cfg = settings.current();
        if (!cardStepApplies(cfg)) {
            return Optional.empty();
        }
        PlanRow plan = plan(tenantId);
        if (freeWithoutTrial(plan)) {
            // PLAN-08d: no card, no hold, no payment wording; an earlier unfinished setup of this signup is dropped
            jdbc.update("DELETE FROM master.billing_card_setups WHERE tenant_id = ?", tenantId);
            return Optional.empty();
        }
        limits.requireNotPaused(); // no NEW token while the platform stop is latched (before the OTP is burned: rolls back)
        BillingEnvironment env = cfg.activeEnvironment();
        boolean eligible = !cfg.oneTrialPerCard() || !marks.emailMarked(env, ownerEmail);
        String token = "cst_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(24));
        Instant expires = clock.now().plus(TOKEN_TTL);
        if (existing.isPresent() && !existing.get().awaiting()) {
            // CARD_ON_FILE row whose authorization is gone (deactivated / purged): start the step again
            jdbc.update("DELETE FROM master.billing_card_setups WHERE tenant_id = ?", tenantId);
        }
        setups.upsertAwaiting(tenantId, CardHasher.sha256(token), expires, env, eligible, hasher.emailForCounters(ownerEmail));
        int trialDays = eligible ? plan.trialDays() : 0;
        CardSetupView view = new CardSetupView(new Plan(plan.code(), plan.name()), plan.interval().name(), eligible, trialDays,
                clock.now().plus(Duration.ofDays(trialDays)), plan.price(), cfg.cardVerificationAmountPesewas(), "GHS",
                trialDays == 0 && plan.price() > 0);
        return Optional.of(new Opened(token, expires, view));
    }

    /** A fresh OTP (resend) invalidates the old token of an AWAITING_CARD signup. */
    @Transactional(propagation = Propagation.REQUIRED)
    public void invalidateToken(long tenantId) {
        setups.invalidateToken(tenantId);
    }

    /** The setup row of a signup, for the status endpoint and the resend rule. */
    public Optional<CardSetupRepository.Setup> setup(long tenantId) {
        return setups.byTenant(tenantId);
    }

    /** SIGNUP-RESUME-01: the setup row under a row lock (resume and abandon decide on it in the caller's transaction). */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<CardSetupRepository.Setup> lockSetup(long tenantId) {
        return setups.lockByTenant(tenantId);
    }

    /** SIGNUP-RESUME-01 abandon: the card session of the signup dies with it (an open checkout reference is abandoned too). */
    @Transactional(propagation = Propagation.MANDATORY)
    public void discard(long tenantId) {
        jdbc.update("DELETE FROM master.billing_card_setups WHERE tenant_id = ?", tenantId);
    }

    private PlanRow plan(long tenantId) {
        return jdbc.queryForObject("SELECT p.code, p.name, p.trial_days, p.monthly_price_pesewas, p.annual_discount_percent, "
                + "t.signup_interval FROM master.plans p JOIN master.tenants t ON t.plan_id = p.id WHERE t.id = ?",
                (rs, i) -> new PlanRow(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getInt(5),
                        BillingInterval.valueOf(rs.getString(6))), tenantId);
    }

    // ------------------------------------------------------------------------------------------------ provisioning complete

    /**
     * Runs in the SAME transaction as the tenant becoming ACTIVE (billing.md 5.5). With a card on file it creates the
     * subscription. A free trial (the plan has at least one trial day and oneTrialPerCard did not withhold it): E1 (TRIALING,
     * PAYSTACK, locked price, {@code next_billing_at = trial_ends_at}) and the one-trial marks. No free trial (PLAN-07a, 7.13):
     * E21 (AWAITING_PAYMENT, access LOCKED, no billing date: nothing is charged until the member pays), no marks, and the
     * FIRST_PAYMENT_REQUIRED notice. The lock exists from the very transaction in which the store becomes ACTIVE.
     *
     * @return false when the tenant has no card on file (the caller then keeps the pre-billing trial rule)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean onProvisioned(long tenantId) {
        Optional<CardSetupRepository.Setup> setup = setups.lockByTenant(tenantId);
        if (setup.isEmpty() || setup.get().awaiting() || setup.get().authorizationId() == null) {
            return false;
        }
        if (state.find(tenantId).isPresent()) {
            return true; // reprovisioned: the subscription exists, the trial is never reset
        }
        if (freeWithoutTrial(plan(tenantId))) {
            // PLAN-08e L1: a card on file but the plan became free without a trial before provisioning (moved by the platform admin,
            // or its price edited to 0): the same free store as without the card step (7.13.1), MANUAL with no dates, never a PAYSTACK
            // row with a period that the renewal job would pick up
            state.startTrialIfUnset(tenantId);
            return true;
        }
        CardSetupRepository.Setup s = setup.get();
        BillingEnvironment env = s.environment();
        Map<String, Object> t = jdbc.queryForMap("SELECT plan_id, owner_email, display_name FROM master.tenants WHERE id = ?", tenantId);
        long planId = ((Number) t.get("plan_id")).longValue();
        String ownerEmail = String.valueOf(t.get("owner_email"));
        PlanRow plan = plan(tenantId);
        boolean trial = Boolean.TRUE.equals(s.trialGranted()) && plan.trialDays() > 0;
        Instant now = clock.now();
        if (trial) {
            Instant trialEnds = now.plus(Duration.ofDays(plan.trialDays()));
            // PLAN-08h: the chosen interval and its catalog price (the first charge at the trial end buys one interval)
            BillingEvent e = BillingEvent.of(BillingEventType.TRIAL_STARTED, now).withPlan(planId, plan.interval())
                    .withTrialEndsAt(trialEnds).withNextBillingAt(trialEnds).withLockedPrice(plan.price())
                    .withEnvironment(env.name());
            state.startTrial(tenantId, e, BillingActor.SYSTEM);
            marks.mark(env, hasher.email(env, ownerEmail), authorizations.signatureHmac(s.authorizationId()).orElse(null));
            return true;
        }
        // pay first (PLAN-07a): no zero-length trial, no automatic charge; no marks (no trial started)
        BillingEvent e = BillingEvent.of(BillingEventType.AWAITING_PAYMENT_STARTED, now).withPlan(planId, plan.interval())
                .withLockedPrice(plan.price()).withEnvironment(env.name());
        state.startAwaitingPayment(tenantId, e, BillingActor.SYSTEM);
        if (plan.price() <= 0) { // a free plan: nothing to pay, the store opens at once (E24 without a payment)
            Instant end = com.example.perfume_budget.platform.billing.job.TrialEndService.addInterval(now, plan.interval());
            state.submit(tenantId, BillingEvent.of(BillingEventType.FIRST_PAYMENT_SUCCEEDED, now).withPeriod(now, end).withNextBillingAt(end),
                    BillingActor.SYSTEM, null, "free plan, nothing to pay");
            return true;
        }
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("shopName", String.valueOf(t.get("display_name")));
        vars.put("planName", plan.name());
        vars.put("amount", Money.decimal(plan.price()));
        authorizations.byId(s.authorizationId()).ifPresent(c -> vars.put("cardLast4", c.last4()));
        vars.put("reason", plan.trialDays() > 0 ? "TRIAL_ALREADY_USED" : "NO_TRIAL_ON_PLAN");
        vars.put("billingUrl", "/admin/settings/billing");
        outbox.enqueue(NotificationKind.FIRST_PAYMENT_REQUIRED, "first-payment-required:" + tenantId, tenantId, vars);
        return true;
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }
}
