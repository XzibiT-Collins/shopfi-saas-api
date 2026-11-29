package com.example.perfume_budget.platform.billing.card;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.exception.ResourceNotFoundException;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.BillingProperties;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.FindingService;
import com.example.perfume_budget.platform.billing.ledger.PaymentApplyService;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Authorization;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.InitializeCommand;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.InitializeResult;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction;
import com.example.perfume_budget.platform.billing.paystack.PaystackPlatformClient;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The two public card-step operations (billing.md 5.3, 5.4). Hosted checkout only: no card data ever reaches this server;
 * the server holds the checkout reference, verifies it with Paystack and keeps only the reusable authorization (encrypted).
 * The token (header only, stored as SHA-256) and every other lookup failure answer the SAME 404, so nothing can be probed.
 */
@Service
@NotPlanGated(reason = "public onboarding card step: master tables and Paystack only, never plan-gated")
public class CardSetupService {

    public static final String CODE_CARD_AUTH_FAILED = "CARD_AUTH_FAILED";
    public static final String CARD_FAILED_MESSAGE = "We could not verify this card. Try another card.";
    public static final String NOT_FOUND_MESSAGE = "Card setup not found or expired";
    static final int MAX_FAILED_ATTEMPTS = 5;
    static final Duration REPLAY_WINDOW = Duration.ofMinutes(15);
    private static final Pattern TOKEN = Pattern.compile("^cst_[A-Za-z0-9_-]{20,64}$");
    private static final Pattern REFERENCE = Pattern.compile("^sub-card-[tl]-[a-z0-9]{24}$");
    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";

    public record Checkout(String checkoutUrl, String reference, long verificationAmountPesewas, String currency, Instant expiresAt) {
    }

    public record Verified(long tenantId, String slug, AuthorizationStore.CardView card, boolean trialGranted, boolean queueProvisioning) {
    }

    private record Resolved(CardSetupRepository.Setup setup, String slug, String ownerEmail, String ownerName, String tenantStatus) {
    }

    private final CardSetupRepository setups;
    private final AuthorizationStore authorizations;
    private final CardStepLimits limits;
    private final CardHasher hasher;
    private final TrialMarks marks;
    private final BillingSettingsService settings;
    private final SignupBilling signup;
    private final PaystackPlatformClient paystack;
    private final PaymentApplyService paymentApply;
    private final BillingPaymentRepository payments;
    private final CardVerifyRefunds refunds;
    private final FindingService findings;
    private final BillingProperties props;
    private final BillingClock clock;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();

    public CardSetupService(CardSetupRepository setups, AuthorizationStore authorizations, CardStepLimits limits, CardHasher hasher,
                            TrialMarks marks, BillingSettingsService settings, SignupBilling signup, PaystackPlatformClient paystack,
                            PaymentApplyService paymentApply, BillingPaymentRepository payments, CardVerifyRefunds refunds,
                            FindingService findings, BillingProperties props, BillingClock clock, JdbcTemplate jdbc,
                            MeterRegistry meters, PlatformTransactionManager txManager) {
        this.setups = setups;
        this.authorizations = authorizations;
        this.limits = limits;
        this.hasher = hasher;
        this.marks = marks;
        this.settings = settings;
        this.signup = signup;
        this.paystack = paystack;
        this.paymentApply = paymentApply;
        this.payments = payments;
        this.refunds = refunds;
        this.findings = findings;
        this.props = props;
        this.clock = clock;
        this.jdbc = jdbc;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    private static ResourceNotFoundException notFound() {
        return new ResourceNotFoundException(NOT_FOUND_MESSAGE);
    }

    /** Header token to its setup, or the uniform 404 (unknown, malformed, expired, killed, replayed after a success). */
    private Resolved resolve(String token, String slugOrNull) {
        if (token == null || !TOKEN.matcher(token).matches()) {
            throw notFound();
        }
        String digest = CardHasher.sha256(token);
        CardSetupRepository.Setup s = setups.byTokenDigest(digest).orElseThrow(CardSetupService::notFound);
        if (!CardHasher.constantTimeEquals(s.tokenDigest(), digest)) {
            throw notFound();
        }
        Instant now = clock.now();
        if (s.tokenExpiresAt() == null || !now.isBefore(s.tokenExpiresAt())) {
            throw notFound();
        }
        if (!s.awaiting() && (s.successAt() == null || !now.isBefore(s.successAt().plus(REPLAY_WINDOW)))) {
            throw notFound(); // a success consumed the token; only the replay window of the same result remains
        }
        Map<String, Object> t = jdbc.query("SELECT slug, owner_email, display_name, status FROM master.tenants WHERE id = ?", rs -> rs.next()
                ? Map.<String, Object>of("slug", rs.getString(1), "email", rs.getString(2), "name", rs.getString(3), "status", rs.getString(4))
                : null, s.tenantId());
        if (t == null || (slugOrNull != null && !slugOrNull.equals(t.get("slug")))) {
            throw notFound();
        }
        return new Resolved(s, (String) t.get("slug"), (String) t.get("email"), (String) t.get("name"), (String) t.get("status"));
    }

    // ------------------------------------------------------------------------------------------------ initialize

    public Checkout initialize(String token, String slug) {
        String normalized = slug == null ? null : slug.strip().toLowerCase(java.util.Locale.ROOT);
        Resolved r = resolve(token, normalized);
        CardSetupRepository.Setup s = r.setup();
        if (!s.awaiting()) {
            throw notFound();
        }
        limits.requireNotPaused();
        BillingSettingsData cfg = settings.current();
        if (!signup.cardStepApplies(cfg)) {
            throw new ApiCodeException(HttpStatus.CONFLICT, "BILLING_NOT_CONFIGURED", "Card payments are not available right now.");
        }
        BillingEnvironment env = s.environment();
        limits.recordAttempt(s.emailDigest(), cfg);
        String reference = "sub-card-" + BillingReferences.letter(env) + "-" + randomRef(24);
        InitializeCommand cmd = new InitializeCommand(r.ownerEmail(), cfg.cardVerificationAmountPesewas(), reference,
                Map.of("kind", "card_setup", "tenantId", String.valueOf(s.tenantId())), props.callbackBaseUrl() + "/signup/card/callback");
        PaystackResult<InitializeResult> res = paystack.initialize(env, cmd);
        if (res instanceof PaystackResult.Ok<InitializeResult> ok) {
            tx.executeWithoutResult(st -> setups.setReference(s.tenantId(), reference)); // abandons any earlier reference
            return new Checkout(ok.value().authorizationUrl(), reference, cfg.cardVerificationAmountPesewas(), "GHS",
                    s.tokenExpiresAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        }
        meters.counter("shopfi.billing.card.initialize.failed", "result", res.getClass().getSimpleName()).increment();
        if (res instanceof PaystackResult.NotConfigured<InitializeResult> || res instanceof PaystackResult.KeyRejected<InitializeResult>) {
            throw new ApiCodeException(HttpStatus.CONFLICT, "BILLING_NOT_CONFIGURED", "Card payments are not available right now.");
        }
        throw BillingErrors.providerUnavailable(); // includes a checkout URL on another host (the client refuses it and alerts)
    }

    // ------------------------------------------------------------------------------------------------ callback verify

    public Verified callbackVerify(String token, String reference) {
        Resolved r = resolve(token, null);
        CardSetupRepository.Setup s = r.setup();
        if (!s.awaiting()) { // the replay of a success inside the window: same result, no side effects (except a missed provisioning queue)
            if (reference == null || !reference.equals(s.reference())) {
                throw notFound();
            }
            return replay(r);
        }
        if (reference == null || !REFERENCE.matcher(reference).matches() || !reference.equals(s.reference())) {
            throw failed(s, "UNKNOWN", false);
        }
        BillingEnvironment env = s.environment();
        BillingSettingsData cfg = settings.current();
        if (!signup.cardStepApplies(cfg)) {
            throw new ApiCodeException(HttpStatus.CONFLICT, "BILLING_NOT_CONFIGURED", "Card payments are not available right now.");
        }
        PaystackResult<Transaction> res = paystack.verify(env, reference);
        if (res instanceof PaystackResult.NotConfigured<Transaction> || res instanceof PaystackResult.KeyRejected<Transaction>) {
            throw new ApiCodeException(HttpStatus.CONFLICT, "BILLING_NOT_CONFIGURED", "Card payments are not available right now.");
        }
        if (res instanceof PaystackResult.Unavailable<Transaction> || res instanceof PaystackResult.UnknownOutcome<Transaction>) {
            throw BillingErrors.providerUnavailable(); // the verify is repeatable: the token and reference are kept
        }
        if (!(res instanceof PaystackResult.Ok<Transaction> ok) || ok.value() == null) {
            throw failed(s, "UNKNOWN", false);
        }
        Transaction t = ok.value();
        String bad = rejection(t, reference, r.ownerEmail(), cfg);
        if (bad != null) {
            boolean moneyMoved = "success".equals(t.status());
            if (moneyMoved) {
                recordHeldMoney(r, env, t, cfg, bad);
            }
            boolean decline = bad.equals("DECLINED") || bad.equals("NOT_REUSABLE") || bad.equals("NOT_CARD");
            if (decline) {
                limits.recordDecline(s.emailDigest(), cfg);
            }
            throw failed(s, bad, true);
        }
        return accept(r, env, t, cfg);
    }

    /** The reason code of a verification that must be refused, or null when every rule of 5.4 holds. */
    private String rejection(Transaction t, String reference, String ownerEmail, BillingSettingsData cfg) {
        if (!reference.equals(t.reference())) {
            return "UNKNOWN";
        }
        String status = t.status() == null ? "" : t.status();
        switch (status) {
            case "success" -> { }
            case "failed", "reversed" -> {
                return "DECLINED";
            }
            case "abandoned", "pending", "ongoing", "queued", "processing" -> {
                return "ABANDONED";
            }
            default -> {
                return "UNKNOWN";
            }
        }
        if (t.amountPesewas() != cfg.cardVerificationAmountPesewas() || !"GHS".equals(t.currency())) {
            return "AMOUNT_MISMATCH";
        }
        if (t.customerEmail() == null || !t.customerEmail().equalsIgnoreCase(ownerEmail)) {
            return "EMAIL_MISMATCH";
        }
        Authorization a = t.authorization();
        if (a == null || !a.reusable() || a.code() == null) {
            return "NOT_REUSABLE";
        }
        if (a.channel() == null || !cfg.recurringChannels().contains(a.channel())) {
            return "NOT_CARD";
        }
        return null;
    }

    /**
     * Money was taken (status success) but the card is refused: the hold is recorded (a mismatch flags the row and raises a
     * finding for ops) and, when it is exactly the hold, refunded at once. Nothing else is stored: no card is kept.
     */
    private void recordHeldMoney(Resolved r, BillingEnvironment env, Transaction t, BillingSettingsData cfg, String why) {
        Long refundId = tx.execute(st -> {
            if (payments.find(env, t.reference()).isPresent()) {
                return null;
            }
            long paymentId = payments.insertInitiated(r.setup().tenantId(), r.slug(), r.ownerEmail(), env, t.reference(), "CARD_VERIFY",
                    cfg.cardVerificationAmountPesewas(), 1, r.ownerEmail(), null, null);
            paymentApply.applyVerifiedCharge(env, t, BillingActor.SYSTEM);
            boolean exact = t.amountPesewas() == cfg.cardVerificationAmountPesewas() && "GHS".equals(t.currency());
            if (!exact || why.equals("AMOUNT_MISMATCH") || why.equals("EMAIL_MISMATCH")) {
                findings.raise(env, "STATUS_MISMATCH", t.reference(), "card-hold:" + why, r.setup().tenantId(), r.slug(), "SUCCESS",
                        cfg.cardVerificationAmountPesewas(), "success", t.amountPesewas(), null);
                return null; // ops decides (the payment is flagged); never an automatic refund of an amount we did not ask for
            }
            return refunds.insertOwed(r.setup().tenantId(), paymentId, env, cfg.cardVerificationAmountPesewas());
        });
        if (refundId != null) {
            refunds.execute(refundId);
        }
    }

    private Verified accept(Resolved r, BillingEnvironment env, Transaction t, BillingSettingsData cfg) {
        long tenantId = r.setup().tenantId();
        record Done(Verified view, Long refundId) {
        }
        Done done = tx.execute(st -> {
            CardSetupRepository.Setup s = setups.lockByTenant(tenantId).orElseThrow(CardSetupService::notFound);
            if (!s.awaiting()) { // a concurrent callback finished first
                return new Done(replay(r), null);
            }
            Authorization a = t.authorization();
            String cardDigest = hasher.card(env, a.signature());
            boolean granted = s.trialEligible() && (!cfg.oneTrialPerCard() || !marks.cardMarked(env, cardDigest));
            long authId = authorizations.storeDefault(tenantId, env, t.reference(), a);
            long paymentId = payments.find(env, t.reference()).map(p -> p.id()).orElseGet(() ->
                    payments.insertInitiated(tenantId, r.slug(), r.ownerEmail(), env, t.reference(), "CARD_VERIFY",
                            cfg.cardVerificationAmountPesewas(), 1, r.ownerEmail(), null, null));
            paymentApply.applyVerifiedCharge(env, t, BillingActor.SYSTEM);
            long refundId = refunds.insertOwed(tenantId, paymentId, env, cfg.cardVerificationAmountPesewas());
            setups.markOnFile(tenantId, authId, granted, clock.now());
            return new Done(new Verified(tenantId, r.slug(), authorizations.byId(authId).orElseThrow(), granted, true), refundId);
        });
        if (done.refundId() != null) {
            refunds.execute(done.refundId()); // after the commit; a failure leaves the row for the billing round
        }
        meters.counter("shopfi.billing.card.accepted").increment();
        return done.view();
    }

    private Verified replay(Resolved r) {
        CardSetupRepository.Setup s = setups.byTenant(r.setup().tenantId()).orElseThrow(CardSetupService::notFound);
        AuthorizationStore.CardView card = authorizations.byId(s.authorizationId() == null ? -1 : s.authorizationId())
                .orElseThrow(CardSetupService::notFound);
        // provisioning is queued only while the tenant is still PENDING (nobody claimed it): the claim itself is atomic
        boolean pending = jdbc.queryForObject("SELECT status FROM master.tenants WHERE id = ?", String.class, s.tenantId()).equals("PENDING");
        return new Verified(s.tenantId(), r.slug(), card, Boolean.TRUE.equals(s.trialGranted()), pending);
    }

    /** CARD_AUTH_FAILED (400). Counts toward the 5 attempts of the token only when {@code count}; the 5th kills the token. */
    private ApiCodeException failed(CardSetupRepository.Setup s, String reason, boolean count) {
        int failures = tx.execute(st -> {
            int n = count ? setups.addFailure(s.tenantId()) : s.failedAttempts();
            if (n >= MAX_FAILED_ATTEMPTS) {
                setups.killToken(s.tenantId());
            }
            return n;
        });
        meters.counter("shopfi.billing.card.failed", "reason", reason).increment();
        return new ApiCodeException(HttpStatus.BAD_REQUEST, CODE_CARD_AUTH_FAILED, CARD_FAILED_MESSAGE,
                Map.of("retryAllowed", failures < MAX_FAILED_ATTEMPTS, "reason", reason));
    }

    private String randomRef(int n) {
        StringBuilder b = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            b.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return b.toString();
    }

}
