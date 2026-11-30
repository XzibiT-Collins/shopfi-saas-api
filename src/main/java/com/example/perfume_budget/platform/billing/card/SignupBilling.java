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

    public record CardSetupView(Plan plan, boolean trialEligible, int trialDays, Instant trialEndsAtEstimate, long firstChargePesewas,
                                long verificationAmountPesewas, String currency) {
    }

    /** {@code plainToken} is shown exactly once, in the verify response. */
    public record Opened(String plainToken, Instant expiresAt, CardSetupView view) {
        @Override
        public String toString() {
            return "Opened[expiresAt=" + expiresAt + "]";
        }
    }

    private record PlanRow(String code, String name, int trialDays, long monthlyPricePesewas) {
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

    /** The public plans envelope flag: true only when the card step would apply to a signup now. */
    public boolean cardRequiredNow() {
        return cardStepApplies();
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
        limits.requireNotPaused(); // no NEW token while the platform stop is latched (before the OTP is burned: rolls back)
        BillingEnvironment env = cfg.activeEnvironment();
        boolean eligible = !cfg.oneTrialPerCard() || !marks.emailMarked(env, ownerEmail);
        PlanRow plan = plan(tenantId);
        String token = "cst_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(24));
        Instant expires = clock.now().plus(TOKEN_TTL);
        if (existing.isPresent() && !existing.get().awaiting()) {
            // CARD_ON_FILE row whose authorization is gone (deactivated / purged): start the step again
            jdbc.update("DELETE FROM master.billing_card_setups WHERE tenant_id = ?", tenantId);
        }
        setups.upsertAwaiting(tenantId, CardHasher.sha256(token), expires, env, eligible, hasher.emailForCounters(ownerEmail));
        int trialDays = eligible ? plan.trialDays() : 0;
        CardSetupView view = new CardSetupView(new Plan(plan.code(), plan.name()), eligible, trialDays,
                clock.now().plus(Duration.ofDays(trialDays)), plan.monthlyPricePesewas(), cfg.cardVerificationAmountPesewas(), "GHS");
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

    private PlanRow plan(long tenantId) {
        return jdbc.queryForObject("SELECT p.code, p.name, p.trial_days, p.monthly_price_pesewas FROM master.plans p "
                + "JOIN master.tenants t ON t.plan_id = p.id WHERE t.id = ?",
                (rs, i) -> new PlanRow(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getLong(4)), tenantId);
    }

    // ------------------------------------------------------------------------------------------------ provisioning complete

    /**
     * Runs in the SAME transaction as the tenant becoming ACTIVE (billing.md 5.5). With a card on file it creates the
     * subscription (E1: TRIALING, PAYSTACK, locked price, {@code next_billing_at = trial_ends_at}) and, when a trial is
     * granted, writes the one-trial marks; a withheld trial starts a zero-length trial and queues TRIAL_NOT_GRANTED.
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
        CardSetupRepository.Setup s = setup.get();
        BillingEnvironment env = s.environment();
        Map<String, Object> t = jdbc.queryForMap("SELECT plan_id, owner_email, display_name FROM master.tenants WHERE id = ?", tenantId);
        long planId = ((Number) t.get("plan_id")).longValue();
        String ownerEmail = String.valueOf(t.get("owner_email"));
        PlanRow plan = plan(tenantId);
        boolean granted = Boolean.TRUE.equals(s.trialGranted());
        Instant now = clock.now();
        Instant trialEnds = granted ? now.plus(Duration.ofDays(plan.trialDays())) : now;
        BillingEvent e = BillingEvent.of(BillingEventType.TRIAL_STARTED, now).withPlan(planId, BillingInterval.MONTHLY)
                .withTrialEndsAt(trialEnds).withNextBillingAt(trialEnds).withLockedPrice(plan.monthlyPricePesewas())
                .withEnvironment(env.name());
        state.startTrial(tenantId, e, BillingActor.SYSTEM);
        if (granted) {
            marks.mark(env, hasher.email(env, ownerEmail), authorizations.signatureHmac(s.authorizationId()).orElse(null));
        } else {
            Map<String, String> vars = new LinkedHashMap<>();
            vars.put("shopName", String.valueOf(t.get("display_name")));
            vars.put("planName", plan.name());
            vars.put("amount", Money.decimal(plan.monthlyPricePesewas()));
            authorizations.byId(s.authorizationId()).ifPresent(c -> vars.put("cardLast4", c.last4()));
            outbox.enqueue(NotificationKind.TRIAL_NOT_GRANTED, "trial-not-granted:" + tenantId, tenantId, vars);
        }
        return true;
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }
}
