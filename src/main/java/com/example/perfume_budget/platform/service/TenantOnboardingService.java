package com.example.perfume_budget.platform.service;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.events.UserRegistrationEvent;
import com.example.perfume_budget.exception.BadRequestException;
import com.example.perfume_budget.exception.DuplicateResourceException;
import com.example.perfume_budget.exception.RateLimitExceededException;
import com.example.perfume_budget.exception.ResourceNotFoundException;
import com.example.perfume_budget.platform.dto.OnboardingStatusResponse;
import com.example.perfume_budget.platform.dto.TenantResendRequest;
import com.example.perfume_budget.platform.dto.TenantSignupRequest;
import com.example.perfume_budget.platform.dto.TenantVerifyRequest;
import com.example.perfume_budget.platform.enums.TenantStatus;
import com.example.perfume_budget.platform.model.Tenant;
import com.example.perfume_budget.platform.model.TenantSignup;
import com.example.perfume_budget.platform.repository.TenantRepository;
import com.example.perfume_budget.platform.repository.TenantSignupRepository;
import com.example.perfume_budget.tenancy.InvalidProvisioningRequestException;
import com.example.perfume_budget.tenancy.ProvisioningRequest;
import com.example.perfume_budget.tenancy.TenantProvisioningException;
import com.example.perfume_budget.tenancy.TenantProvisioningService;
import com.example.perfume_budget.tenancy.TenantResolutionProperties;
import com.example.perfume_budget.tenancy.TenantSlugs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.task.TaskExecutor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;

/**
 * Public self-service onboarding (PLATFORM scope, no tenant context).
 *
 * <p>State machine as seen by clients: PENDING -> PROVISIONING -> ACTIVE | FAILED.
 * <ul>
 *   <li>signup: master tx inserts Tenant(PENDING) + {@link TenantSignup} (BCrypt hash of the stripped password,
 *       salted hash of a SecureRandom OTP); the OTP email event is published after commit.</li>
 *   <li>verify: master tx under a row lock checks lockout/expiry/OTP and counts failures. On success the row is
 *       <b>left PENDING</b> with {@code verified_at} set, and provisioning is submitted to a dedicated executor;
 *       {@code TenantProvisioningService.provision} itself performs the atomic PENDING/FAILED -> PROVISIONING claim
 *       (PROV-01 compare-and-set), so exactly one worker can ever provision a tenant. Status reports a verified
 *       PENDING tenant as PROVISIONING.</li>
 *   <li>the worker deletes the signup row (and so the password hash) when provisioning succeeds.</li>
 * </ul>
 * The raw password and OTP are never logged or persisted.
 */
@NotPlanGated(reason = "onboarding and its asynchronous provisioning are never plan-gated (plans.md 18 item 10)")
@Slf4j
@Service
public class TenantOnboardingService {

    /** API-01 AC0: stable {@code data.code} of the two verify 429s (a 15 minute lockout vs a 30 second executor-busy). */
    public static final String CODE_OTP_LOCKED = "OTP_LOCKED";
    public static final String CODE_BUSY = "ONBOARDING_BUSY";
    /** PLAN-08h (onboarding.md 3): the signup named a plan the sign-up does not offer (one answer for every reason). */
    public static final String CODE_PLAN_UNAVAILABLE = "SIGNUP_PLAN_UNAVAILABLE";
    public static final String CODE_INTERVAL_INVALID = "SIGNUP_INTERVAL_INVALID";
    static final String PLAN_UNAVAILABLE_MESSAGE = "This plan is not available for sign-up. Choose one of the plans on the pricing page.";
    static final String INTERVAL_INVALID_MESSAGE = "Choose monthly or annual billing.";
    private static final java.util.regex.Pattern PLAN_CODE = java.util.regex.Pattern.compile("^[A-Za-z][A-Za-z0-9_]{1,31}$");

    static final String GENERIC_VERIFY_FAILURE = "Invalid or expired verification code";
    private static final int MIN_PASSWORD = 8;
    private static final int MAX_PASSWORD_BYTES = 72; // BCrypt silently truncates beyond this

    private final TenantRepository tenantRepository;
    private final TenantSignupRepository signupRepository;
    private final TenantProvisioningService provisioningService;
    private final PasswordEncoder passwordEncoder;
    private final ApplicationEventPublisher eventPublisher;
    private final TaskExecutor onboardingExecutor;
    private final OnboardingProperties props;
    private final TenantResolutionProperties tenantProps;
    private final TransactionTemplate tx;
    private final com.example.perfume_budget.platform.plan.service.PlanService planService;
    private final SecureRandom random = new SecureRandom();
    /** BILL-02 card step; absent in unit tests that build the service by hand (then no card step exists). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.example.perfume_budget.platform.billing.card.SignupBilling signupBilling;

    public TenantOnboardingService(TenantRepository tenantRepository, TenantSignupRepository signupRepository,
                                   TenantProvisioningService provisioningService, PasswordEncoder passwordEncoder,
                                   ApplicationEventPublisher eventPublisher,
                                   @Qualifier("onboardingTaskExecutor") TaskExecutor onboardingExecutor,
                                   OnboardingProperties props, TenantResolutionProperties tenantProps,
                                   PlatformTransactionManager txManager,
                                   com.example.perfume_budget.platform.plan.service.PlanService planService) {
        this.planService = planService;
        this.tenantRepository = tenantRepository;
        this.signupRepository = signupRepository;
        this.provisioningService = provisioningService;
        this.passwordEncoder = passwordEncoder;
        this.eventPublisher = eventPublisher;
        this.onboardingExecutor = onboardingExecutor;
        this.props = props;
        this.tenantProps = tenantProps;
        this.tx = new TransactionTemplate(txManager);
    }

    // ------------------------------------------------------------------------------------------ signup

    public OnboardingStatusResponse signup(TenantSignupRequest req) {
        String slug = TenantSlugs.normalize(req.slug()); // allow-list; reserved/over-length -> 400
        String schemaName = TenantSlugs.schemaNameFor(slug);
        String email = normalizeEmail(req.ownerEmail());
        String password = req.password() == null ? "" : req.password().strip();
        if (password.length() < MIN_PASSWORD || password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new BadRequestException("Password must be at least " + MIN_PASSWORD + " characters and at most "
                    + MAX_PASSWORD_BYTES + " bytes");
        }
        String planCode = requestedPlanCode(req.plan()); // null = the default sign-up plan (old clients)
        com.example.perfume_budget.platform.billing.state.BillingInterval interval = requestedInterval(req.interval());
        String displayName = req.displayName().strip();
        String fullName = req.ownerFullName().strip();
        if (displayName.isEmpty() || fullName.isEmpty()) {
            throw new BadRequestException("displayName and ownerFullName must not be blank");
        }

        String hash = passwordEncoder.encode(password); // before any DB work; plaintext goes no further
        String otp = generateOtp();
        String salt = randomHex(16);
        LocalDateTime now = LocalDateTime.now();

        try {
            tx.executeWithoutResult(s -> {
                tenantRepository.deleteStalePending(slug, email, now.minusHours(props.getPendingTtlHours()));
                if (tenantRepository.existsBySlug(slug) || tenantRepository.existsByOwnerEmail(email)) {
                    throw new DuplicateResourceException("Slug or owner email is already registered");
                }
                // PLAN-08h: the chosen plan, validated in THIS transaction (a plan deactivated meanwhile is refused), or the
                // default sign-up plan when none was sent; TRIALING, trial end null until provisioning completes
                long planId = planCode == null ? planService.defaultSignupPlanId()
                        : planService.signupPlanId(planCode).orElseThrow(TenantOnboardingService::planUnavailable);
                Tenant tenant = tenantRepository.saveAndFlush(Tenant.builder()
                        .slug(slug).displayName(displayName).schemaName(schemaName)
                        .status(TenantStatus.PENDING)
                        .planId(planId)
                        .signupInterval(interval)
                        .subscriptionStatus(com.example.perfume_budget.platform.enums.SubscriptionStatus.TRIALING)
                        .ownerEmail(email).build());
                signupRepository.saveAndFlush(TenantSignup.builder()
                        .tenantId(tenant.getId()).ownerFullName(fullName).passwordHash(hash)
                        .otpSalt(salt).otpHash(hashOtp(salt, otp))
                        .otpExpiresAt(now.plusMinutes(props.getOtpValidMinutes()))
                        .failedAttempts(0).resendCount(0).lastOtpSentAt(now).createdAt(now).build());
            });
        } catch (DataIntegrityViolationException race) {
            throw new DuplicateResourceException("Slug or owner email is already registered");
        }
        // After commit. Existing email path: UserRegistrationEvent -> OTPEmailSendHandler (@Async) -> EmailService.
        eventPublisher.publishEvent(new UserRegistrationEvent(email, otp));
        log.info("Onboarding signup accepted for slug {}", slug);
        return new OnboardingStatusResponse(slug, TenantStatus.PENDING.name(), null, null);
    }

    /** PLAN-08h: null when no plan was sent; the upper-cased code when it is well formed; 400 otherwise (blank included). */
    static String requestedPlanCode(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.strip();
        if (!PLAN_CODE.matcher(v).matches()) { // ASCII only BEFORE upper-casing, so no other string can map onto a code
            throw planUnavailable();
        }
        return v.toUpperCase(Locale.ROOT);
    }

    /** PLAN-08h: MONTHLY when none was sent; MONTHLY or ANNUAL in any case; 400 otherwise. */
    static com.example.perfume_budget.platform.billing.state.BillingInterval requestedInterval(String raw) {
        if (raw == null) {
            return com.example.perfume_budget.platform.billing.state.BillingInterval.MONTHLY;
        }
        String v = raw.strip();
        if (v.equalsIgnoreCase("MONTHLY")) {
            return com.example.perfume_budget.platform.billing.state.BillingInterval.MONTHLY;
        }
        if (v.equalsIgnoreCase("ANNUAL")) {
            return com.example.perfume_budget.platform.billing.state.BillingInterval.ANNUAL;
        }
        throw new com.example.perfume_budget.exception.ApiCodeException(org.springframework.http.HttpStatus.BAD_REQUEST,
                CODE_INTERVAL_INVALID, INTERVAL_INVALID_MESSAGE);
    }

    private static com.example.perfume_budget.exception.ApiCodeException planUnavailable() {
        return new com.example.perfume_budget.exception.ApiCodeException(org.springframework.http.HttpStatus.BAD_REQUEST,
                CODE_PLAN_UNAVAILABLE, PLAN_UNAVAILABLE_MESSAGE);
    }

    // ------------------------------------------------------------------------------------------ verify

    private enum Outcome { OK, WRONG, LOCKED }

    /** {@code consumed} carries the pre-verify OTP state so it can be restored if the executor rejects the job. */
    private record VerifyResult(Outcome outcome, ProvisioningRequest request, Long tenantId, long retryAfter,
                                String[] consumed, LocalDateTime consumedExpiry,
                                com.example.perfume_budget.platform.billing.card.SignupBilling.Opened card) {
        VerifyResult(Outcome outcome, ProvisioningRequest request, Long tenantId, long retryAfter) {
            this(outcome, request, tenantId, retryAfter, null, null, null);
        }
    }

    public OnboardingStatusResponse verify(TenantVerifyRequest req) {
        String slug = tryNormalizeSlug(req.slug());
        String email = normalizeEmail(req.email());
        String otp = req.otp() == null ? "" : req.otp().strip();
        if (slug == null) {
            throw new BadRequestException(GENERIC_VERIFY_FAILURE);
        }

        VerifyResult r = tx.execute(s -> doVerify(slug, email, otp));
        if (r == null || r.outcome() == Outcome.WRONG) {
            throw new BadRequestException(GENERIC_VERIFY_FAILURE);
        }
        if (r.outcome() == Outcome.LOCKED) {
            throw new com.example.perfume_budget.exception.RetryAfterApiCodeException(
                    org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, CODE_OTP_LOCKED,
                    "Too many incorrect codes. Try again later.", r.retryAfter());
        }
        if (r.card() != null) { // billing.md 5.1: the card step comes first; provisioning is queued when the card is on file
            return new OnboardingStatusResponse(slug, TenantStatus.PROVISIONING.name(), null, null, "AWAITING_CARD", true,
                    r.card().plainToken(), r.card().expiresAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS), r.card().view());
        }
        try {
            onboardingExecutor.execute(() -> runProvisioning(r.request(), r.tenantId()));
        } catch (RejectedExecutionException busy) {
            // Nothing was provisioned: hand the one-time code back so the owner can simply retry.
            tx.executeWithoutResult(s -> {
                signupRepository.clearVerified(r.tenantId());
                signupRepository.findByTenantIdForUpdate(r.tenantId()).ifPresent(su -> {
                    su.setOtpSalt(r.consumed()[0]);
                    su.setOtpHash(r.consumed()[1]);
                    su.setOtpExpiresAt(r.consumedExpiry());
                    signupRepository.saveAndFlush(su);
                });
            });
            throw new com.example.perfume_budget.exception.RetryAfterApiCodeException(
                    org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, CODE_BUSY, "Onboarding is busy, retry shortly", 30);
        }
        OnboardingStatusResponse accepted = new OnboardingStatusResponse(slug, TenantStatus.PROVISIONING.name(), null, null);
        return cardStepRow(r.tenantId()) ? accepted.withPhase("PROVISIONING", false) : accepted;
    }

    /** True when this signup went through the card step (a setup row exists): its responses carry the additive keys. */
    private boolean cardStepRow(Long tenantId) {
        return signupBilling != null && tenantId != null && signupBilling.setup(tenantId).isPresent();
    }

    /**
     * Queues provisioning after the card is on file (billing.md 5.4): the same worker as {@link #verify}; the claim inside
     * {@code provision} is atomic, so a repeated call can never provision twice. 429 ONBOARDING_BUSY when the executor is full
     * (the callback is idempotent for 15 minutes: the retry queues it again).
     */
    public void startProvisioningAfterCard(long tenantId) {
        ProvisioningRequest pr = tx.execute(s -> {
            Tenant t = tenantRepository.findById(tenantId).orElse(null);
            TenantSignup su = signupRepository.findByTenantId(tenantId).orElse(null);
            if (t == null || su == null || (t.getStatus() != TenantStatus.PENDING && t.getStatus() != TenantStatus.FAILED)) {
                return null;
            }
            return new ProvisioningRequest(t.getSlug(), t.getDisplayName(), t.getOwnerEmail(), su.getOwnerFullName(), su.getPasswordHash());
        });
        if (pr == null) {
            return;
        }
        try {
            onboardingExecutor.execute(() -> runProvisioning(pr, tenantId));
        } catch (RejectedExecutionException busy) {
            throw new com.example.perfume_budget.exception.RetryAfterApiCodeException(
                    org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, CODE_BUSY, "Onboarding is busy, retry shortly", 30);
        }
    }

    /** Runs in a master tx. Failed attempts are returned (not thrown) so the counter commits. */
    private VerifyResult doVerify(String slug, String email, String otp) {
        LocalDateTime now = LocalDateTime.now();
        Tenant tenant = tenantRepository.findBySlug(slug).orElse(null);
        if (tenant == null || !tenant.getOwnerEmail().equalsIgnoreCase(email)
                || (tenant.getStatus() != TenantStatus.PENDING && tenant.getStatus() != TenantStatus.FAILED)) {
            return new VerifyResult(Outcome.WRONG, null, null, 0);
        }
        TenantSignup signup = signupRepository.findByTenantIdForUpdate(tenant.getId()).orElse(null);
        if (signup == null) {
            return new VerifyResult(Outcome.WRONG, null, null, 0);
        }
        if (signup.getLockedUntil() != null) {
            if (signup.getLockedUntil().isAfter(now)) {
                return new VerifyResult(Outcome.LOCKED, null, null,
                        Duration.between(now, signup.getLockedUntil()).toSeconds() + 1);
            }
            signup.setLockedUntil(null);
            signup.setFailedAttempts(0);
        }
        boolean valid = !signup.getOtpExpiresAt().isBefore(now)
                && !otp.isEmpty()
                && MessageDigest.isEqual(hashOtp(signup.getOtpSalt(), otp).getBytes(StandardCharsets.UTF_8),
                signup.getOtpHash().getBytes(StandardCharsets.UTF_8));
        if (!valid) {
            int attempts = signup.getFailedAttempts() + 1;
            signup.setFailedAttempts(attempts);
            if (attempts >= props.getMaxOtpAttempts()) {
                signup.setLockedUntil(now.plusMinutes(props.getLockoutMinutes()));
            }
            signupRepository.saveAndFlush(signup);
            return new VerifyResult(Outcome.WRONG, null, null, 0);
        }
        com.example.perfume_budget.platform.billing.card.SignupBilling.Opened card = signupBilling == null ? null
                : signupBilling.open(tenant.getId(), tenant.getOwnerEmail()).orElse(null);
        // Single use: burn the code on success. Rotating the salt and replacing the hash with a digest of a random
        // value nobody ever sees, and expiring it, means a replay of the same OTP cannot verify again.
        String[] consumed = {signup.getOtpSalt(), signup.getOtpHash()};
        LocalDateTime consumedExpiry = signup.getOtpExpiresAt();
        String burnSalt = randomHex(16);
        signup.setOtpSalt(burnSalt);
        signup.setOtpHash(hashOtp(burnSalt, randomHex(32)));
        signup.setOtpExpiresAt(now.minusSeconds(1));
        signup.setFailedAttempts(0);
        signup.setVerifiedAt(now);
        signupRepository.saveAndFlush(signup);
        ProvisioningRequest pr = new ProvisioningRequest(tenant.getSlug(), tenant.getDisplayName(),
                tenant.getOwnerEmail(), signup.getOwnerFullName(), signup.getPasswordHash());
        return new VerifyResult(Outcome.OK, pr, tenant.getId(), 0, consumed, consumedExpiry, card);
    }

    /** Worker thread. Starts with no TenantContext (dedicated executor); provision() binds/restores its own. */
    void runProvisioning(ProvisioningRequest request, Long tenantId) {
        try {
            provisioningService.provision(request);
            tx.executeWithoutResult(s -> signupRepository.deleteByTenantId(tenantId)); // drops the password hash
        } catch (TenantProvisioningException e) {
            log.error("Async provisioning failed for {} (status FAILED, retryable)", request.slug());
        } catch (Exception e) {
            // Rejected before the saga claimed the row (e.g. already claimed, invalid input): un-verify so the
            // tenant is not reported as PROVISIONING forever.
            log.error("Async provisioning not started for {}: {}", request.slug(), e.getClass().getSimpleName());
            try {
                tx.executeWithoutResult(s -> signupRepository.clearVerified(tenantId));
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    // ------------------------------------------------------------------------------------------ resend

    /** Identical body for every outcome so the endpoint reveals nothing about which signups exist. */
    public static final String RESEND_MESSAGE = "If a pending signup matches, a new verification code has been sent";

    /**
     * Issues a fresh OTP for a PENDING or FAILED signup (the owner's code expired, was lost, or a previous
     * provisioning attempt failed). Policy, chosen so that knowing a slug and email gives an attacker no leverage:
     * <ul>
     *   <li>Silent no-op (same response as success) when: no match, wrong owner email, a verified provisioning is in
     *       flight, the cooldown has not elapsed, the per-signup resend cap is reached, or the signup is locked.</li>
     *   <li>It never clears a lockout and never resets {@code failed_attempts}: an attacker cannot buy fresh guesses
     *       by requesting codes, and cannot unlock someone else's lock for them. The counter only resets on a
     *       successful verify or when a lock expires on its own, so total guesses stay bounded.</li>
     *   <li>A new code replaces the old one (the old one stops working), is valid for the normal OTP window, and
     *       the code is only ever sent to the email stored on the signup, never to the requester's input.</li>
     *   <li>Bounded: {@code onboarding.max-resends} per signup, {@code resend-cooldown-seconds} apart, plus the
     *       per-IP/per-email rate limits in the controller. The abandoned-signup purge window is unchanged.</li>
     * </ul>
     * The cost to a legitimate owner locked out by a griefer is at most the lockout (15 min) instead of the 24 h
     * purge window.
     */
    public void resend(TenantResendRequest req) {
        String slug = tryNormalizeSlug(req.slug());
        String email = normalizeEmail(req.email());
        if (slug == null) {
            return;
        }
        String otp = tx.execute(s -> doResend(slug, email));
        if (otp != null) {
            eventPublisher.publishEvent(new UserRegistrationEvent(email, otp));
            log.info("Onboarding OTP re-sent for slug {}", slug);
        }
    }

    private String doResend(String slug, String email) {
        LocalDateTime now = LocalDateTime.now();
        Tenant tenant = tenantRepository.findBySlug(slug).orElse(null);
        if (tenant == null || !tenant.getOwnerEmail().equalsIgnoreCase(email)
                || (tenant.getStatus() != TenantStatus.PENDING && tenant.getStatus() != TenantStatus.FAILED)) {
            return null;
        }
        TenantSignup signup = signupRepository.findByTenantIdForUpdate(tenant.getId()).orElse(null);
        if (signup == null) {
            return null;
        }
        boolean awaitingCard = signupBilling != null && signupBilling.setup(tenant.getId()).map(c -> c.awaiting()).orElse(false);
        if (tenant.getStatus() == TenantStatus.PENDING && signup.getVerifiedAt() != null && !awaitingCard) {
            return null; // already verified, provisioning in flight
        }
        if (signup.getLockedUntil() != null && signup.getLockedUntil().isAfter(now)) {
            return null;
        }
        if (signup.getResendCount() >= props.getMaxResends()) {
            return null;
        }
        LocalDateTime lastSent = signup.getLastOtpSentAt() != null ? signup.getLastOtpSentAt() : signup.getCreatedAt();
        if (lastSent.plusSeconds(props.getResendCooldownSeconds()).isAfter(now)) {
            return null;
        }
        String otp = generateOtp();
        String salt = randomHex(16);
        signup.setOtpSalt(salt);
        signup.setOtpHash(hashOtp(salt, otp));
        signup.setOtpExpiresAt(now.plusMinutes(props.getOtpValidMinutes()));
        signup.setResendCount(signup.getResendCount() + 1);
        signup.setLastOtpSentAt(now);
        signup.setVerifiedAt(null); // a FAILED attempt may have left it set
        signupRepository.saveAndFlush(signup);
        if (signupBilling != null) {
            signupBilling.invalidateToken(tenant.getId()); // a fresh code gives a fresh card token; the old one dies (billing.md 5.5)
        }
        return otp;
    }

    // ------------------------------------------------------------------------------------------ status

    public OnboardingStatusResponse status(String rawSlug) {
        String slug = tryNormalizeSlug(rawSlug);
        Tenant tenant = slug == null ? null : tenantRepository.findBySlug(slug).orElse(null);
        if (tenant == null || tenant.getStatus() == TenantStatus.SUSPENDED) {
            throw new ResourceNotFoundException("Unknown tenant");
        }
        TenantStatus st = tenant.getStatus();
        if (st == TenantStatus.PENDING) {
            boolean verified = signupRepository.findByTenantId(tenant.getId())
                    .map(s -> s.getVerifiedAt() != null).orElse(false);
            if (verified) {
                st = TenantStatus.PROVISIONING;
            }
        }
        OnboardingStatusResponse base = statusBody(tenant, st);
        var setup = signupBilling == null ? java.util.Optional.<com.example.perfume_budget.platform.billing.card.CardSetupRepository.Setup>empty()
                : signupBilling.setup(tenant.getId());
        if (setup.isPresent() && !(tenant.getStatus() == TenantStatus.PENDING && st == TenantStatus.PENDING)) {
            if (st == TenantStatus.ACTIVE) {
                return base.withPhase("READY", false);
            }
            boolean awaiting = setup.get().awaiting() && st == TenantStatus.PROVISIONING;
            return base.withPhase(awaiting ? "AWAITING_CARD" : "PROVISIONING", awaiting);
        }
        return base;
    }

    private OnboardingStatusResponse statusBody(Tenant tenant, TenantStatus st) {
        if (st == TenantStatus.ACTIVE) {
            java.util.Optional<String> store = com.example.perfume_budget.tenancy.TenantLinkBuilder.subdomainOrigin(
                    props.getPublicScheme(), tenant.getSlug(), tenantProps.getBaseDomain());
            if (store.isPresent()) {
                return new OnboardingStatusResponse(tenant.getSlug(), st.name(), store.get(),
                        store.get() + props.getAdminLoginPath());
            }
        }
        return new OnboardingStatusResponse(tenant.getSlug(), st.name(), null, null);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private static String tryNormalizeSlug(String raw) {
        try {
            return TenantSlugs.normalize(raw);
        } catch (InvalidProvisioningRequestException e) {
            return null;
        }
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
    }

    /** 6-digit OTP from SecureRandom (uniform over 100000-999999). */
    private String generateOtp() {
        return String.valueOf(100000 + random.nextInt(900000));
    }

    private String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        random.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    static String hashOtp(String salt, String otp) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(d.digest((salt + ":" + otp).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
