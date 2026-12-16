package com.app.platform.service;

import com.app.entitlement.NotPlanGated;
import com.app.events.OwnerSignupOtpEvent;
import com.app.exception.BadRequestException;
import com.app.exception.DuplicateResourceException;
import com.app.exception.RateLimitExceededException;
import com.app.exception.ResourceNotFoundException;
import com.app.platform.dto.OnboardingStatusResponse;
import com.app.platform.dto.TenantResendRequest;
import com.app.platform.dto.TenantSignupRequest;
import com.app.platform.dto.TenantVerifyRequest;
import com.app.platform.enums.TenantStatus;
import com.app.platform.model.Tenant;
import com.app.platform.model.TenantSignup;
import com.app.platform.repository.TenantRepository;
import com.app.platform.repository.TenantSignupRepository;
import com.app.tenancy.InvalidProvisioningRequestException;
import com.app.tenancy.ProvisioningRequest;
import com.app.tenancy.TenantProvisioningException;
import com.app.tenancy.TenantProvisioningService;
import com.app.tenancy.TenantResolutionProperties;
import com.app.tenancy.TenantSlugs;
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
import java.time.Instant;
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
 *   <li>SIGNUP-RESUME-01: a signup with the e-mail of an UNFINISHED signup (PENDING, never verified or waiting for its card)
 *       answers RESUME_REQUIRED and e-mails a fresh code (the resend rules); {@code resume} applies the details sent WITH the
 *       correct code (never stored before it); {@code abandon} deletes an unfinished signup given one proof. A never verified
 *       signup is purged after {@code unverified-pending-ttl-minutes}.</li>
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
    private final com.app.platform.plan.service.PlanService planService;
    private final SecureRandom random = new SecureRandom();
    /** BILL-02 card step; absent in unit tests that build the service by hand (then no card step exists). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.app.platform.billing.card.SignupBilling signupBilling;

    public TenantOnboardingService(TenantRepository tenantRepository, TenantSignupRepository signupRepository,
                                   TenantProvisioningService provisioningService, PasswordEncoder passwordEncoder,
                                   ApplicationEventPublisher eventPublisher,
                                   @Qualifier("onboardingTaskExecutor") TaskExecutor onboardingExecutor,
                                   OnboardingProperties props, TenantResolutionProperties tenantProps,
                                   PlatformTransactionManager txManager,
                                   com.app.platform.plan.service.PlanService planService) {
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

    /** SIGNUP-RESUME-01: stable codes of the signup / resume / abandon answers (onboarding.md 3, 3c, 3d). */
    public static final String CODE_EMAIL_REGISTERED = "SIGNUP_EMAIL_REGISTERED";
    public static final String CODE_SLUG_TAKEN = "SIGNUP_SLUG_TAKEN";
    public static final String CODE_PROVISIONING_STARTED = "SIGNUP_PROVISIONING_STARTED";
    public static final String PHASE_RESUME_REQUIRED = "RESUME_REQUIRED";
    public static final String EMAIL_REGISTERED_MESSAGE = "This email already has a shop. Log in or reset your password.";
    public static final String SLUG_TAKEN_MESSAGE = "This shop address is already taken. Choose another.";
    public static final String PROVISIONING_STARTED_MESSAGE = "This shop is already being set up and can no longer be cancelled.";
    public static final String RESUME_MESSAGE = "You've already started setting up a shop with this email. Enter the code we sent to continue.";
    public static final String ABANDONED_MESSAGE = "Signup cancelled. You can start again.";
    static final String GENERIC_ABANDON_FAILURE = "Invalid or expired code or token";
    static final String ONE_PROOF_MESSAGE = "Send exactly one of otp, signupToken or cardSetupToken";
    private static final java.util.regex.Pattern SIGNUP_TOKEN = java.util.regex.Pattern.compile("^sst_[A-Za-z0-9_-]{32}$");
    private static final java.util.regex.Pattern CARD_TOKEN = java.util.regex.Pattern.compile("^cst_[A-Za-z0-9_-]{20,64}$");

    /** The validated, normalised details of a signup or a resume (the password only as its BCrypt hash). */
    private record Details(String slug, String schemaName, String displayName, String fullName, String passwordHash,
                           String planCode, com.app.platform.billing.state.BillingInterval interval) {
    }

    /** Validation shared by signup and resume (same order, same messages); hashes the stripped password last. */
    private Details details(String rawSlug, String rawDisplayName, String rawFullName, String rawPassword, String rawPlan,
                            String rawInterval) {
        String slug = TenantSlugs.normalize(rawSlug); // allow-list; reserved/over-length -> 400
        String schemaName = TenantSlugs.schemaNameFor(slug);
        String password = rawPassword == null ? "" : rawPassword.strip();
        if (password.length() < MIN_PASSWORD || password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new BadRequestException("Password must be at least " + MIN_PASSWORD + " characters and at most "
                    + MAX_PASSWORD_BYTES + " bytes");
        }
        String planCode = requestedPlanCode(rawPlan); // null = the default sign-up plan (old clients)
        com.app.platform.billing.state.BillingInterval interval = requestedInterval(rawInterval);
        String displayName = rawDisplayName.strip();
        String fullName = rawFullName.strip();
        if (displayName.isEmpty() || fullName.isEmpty()) {
            throw new BadRequestException("displayName and ownerFullName must not be blank");
        }
        String hash = passwordEncoder.encode(password); // before any DB work; plaintext goes no further
        return new Details(slug, schemaName, displayName, fullName, hash, planCode, interval);
    }

    private long planIdFor(Details d) {
        return d.planCode() == null ? planService.defaultSignupPlanId()
                : planService.signupPlanId(d.planCode()).orElseThrow(TenantOnboardingService::planUnavailable);
    }

    private record SignupOutcome(OnboardingStatusResponse response, String otp, boolean created) {
    }

    /**
     * {@code 201} a fresh signup (with its {@code signupToken}); {@code 200 RESUME_REQUIRED} when the e-mail has an unfinished signup
     * (a fresh code is e-mailed when the resend rules allow; nothing else changes until the code is verified with POST /resume);
     * {@code 409 SIGNUP_EMAIL_REGISTERED} when the e-mail's shop is past the code and card steps; {@code 409 SIGNUP_SLUG_TAKEN}.
     */
    public OnboardingStatusResponse signup(TenantSignupRequest req) {
        Details d = details(req.slug(), req.displayName(), req.ownerFullName(), req.password(), req.plan(), req.interval());
        String email = normalizeEmail(req.ownerEmail());
        String otp = generateOtp();
        String salt = randomHex(16);
        String signupToken = "sst_" + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(24));
        LocalDateTime now = LocalDateTime.now();

        SignupOutcome out;
        try {
            out = tx.execute(s -> {
                tenantRepository.deleteStalePending(d.slug(), email, now.minusMinutes(props.getUnverifiedPendingTtlMinutes()),
                        now.minusHours(props.getPendingTtlHours()), -1L);
                Long existing = tenantRepository.findIdByOwnerEmail(email).orElse(null);
                Tenant mine = existing == null ? null : tenantRepository.lockById(existing).orElse(null);
                if (mine != null) {
                    TenantSignup su = signupRepository.findByTenantIdForUpdate(mine.getId()).orElse(null);
                    if (!unfinished(mine, su, awaitingCard(mine.getId()))) {
                        throw emailRegistered();
                    }
                    if (!d.slug().equals(mine.getSlug()) && slugHeld(d)) {
                        throw slugTaken();
                    }
                    // AC1: only a fresh code (the resend rules); the stored details, the card token and verified_at stay as they are
                    String code = issueResumeCode(su, now);
                    return new SignupOutcome(new OnboardingStatusResponse(d.slug(), TenantStatus.PENDING.name(), null, null,
                            PHASE_RESUME_REQUIRED, null, null, null, null), code, false);
                }
                if (slugHeld(d)) {
                    throw slugTaken();
                }
                // PLAN-08h: the chosen plan, validated in THIS transaction (a plan deactivated meanwhile is refused), or the
                // default sign-up plan when none was sent; TRIALING, trial end null until provisioning completes
                long planId = planIdFor(d);
                Tenant tenant = tenantRepository.saveAndFlush(Tenant.builder()
                        .slug(d.slug()).displayName(d.displayName()).schemaName(d.schemaName())
                        .status(TenantStatus.PENDING)
                        .planId(planId)
                        .signupInterval(d.interval())
                        .subscriptionStatus(com.app.platform.enums.SubscriptionStatus.TRIALING)
                        .ownerEmail(email).build());
                signupRepository.saveAndFlush(TenantSignup.builder()
                        .tenantId(tenant.getId()).ownerFullName(d.fullName()).passwordHash(d.passwordHash())
                        .otpSalt(salt).otpHash(hashOtp(salt, otp))
                        .otpExpiresAt(now.plusMinutes(props.getOtpValidMinutes()))
                        .signupTokenHash(sha256Hex(signupToken))
                        .failedAttempts(0).resendCount(0).lastOtpSentAt(now).createdAt(now).build());
                return new SignupOutcome(new OnboardingStatusResponse(d.slug(), TenantStatus.PENDING.name(), null, null)
                        .withSignupToken(signupToken), otp, true);
            });
        } catch (DataIntegrityViolationException race) {
            // a concurrent signup took the slug or the e-mail between the checks and the insert
            throw new DuplicateResourceException("Slug or owner email is already registered");
        }
        if (out.otp() != null) {
            // After commit. BRAND-02: OwnerSignupOtpEvent -> OTPEmailSendHandler (@Async) -> EmailService.
            eventPublisher.publishEvent(new OwnerSignupOtpEvent(email, out.otp()));
        }
        log.info("Onboarding signup {} for slug {}", out.created() ? "accepted" : "found an unfinished signup", d.slug());
        return out.response();
    }

    /**
     * After the stale-row purge: a tenant holds the slug, or the schema name it maps to (unique too, so a tenant under another slug
     * can hold it). {@link #slugAvailability} answers the same question read-only via {@link TenantRepository#existsSlugHolder}.
     */
    private boolean slugHeld(Details d) {
        return tenantRepository.existsBySlug(d.slug()) || tenantRepository.existsBySchemaName(d.schemaName());
    }

    /**
     * SLUG-01 {@code GET /slug-availability} (onboarding.md 5c): whether {@code POST /signup} would accept this slug right now, with
     * the signup's own rules: the raw length bound of the request body, {@link TenantSlugs} (INVALID / RESERVED), then taken by a
     * tenant or an unfinished signup that the signup purge would keep, by slug or by schema name (TAKEN). Reads only, never purges;
     * the answer carries nothing about a holder. An owner resuming their own unfinished signup sees it TAKEN (no e-mail here).
     */
    public com.app.platform.dto.SlugAvailabilityResponse slugAvailability(String raw) {
        // TenantSignupRequest @Size(max = 40) applies to the raw value, before the trim
        if (raw == null || raw.length() > TenantSlugs.MAX_LENGTH) {
            return com.app.platform.dto.SlugAvailabilityResponse.invalid();
        }
        String slug;
        try {
            slug = TenantSlugs.normalizeSyntax(raw);
        } catch (InvalidProvisioningRequestException e) {
            return com.app.platform.dto.SlugAvailabilityResponse.invalid();
        }
        if (TenantSlugs.isReserved(slug)) {
            return com.app.platform.dto.SlugAvailabilityResponse.reserved(slug);
        }
        LocalDateTime now = LocalDateTime.now();
        boolean held = tenantRepository.existsSlugHolder(slug, TenantSlugs.schemaNameFor(slug),
                now.minusMinutes(props.getUnverifiedPendingTtlMinutes()), now.minusHours(props.getPendingTtlHours()));
        return held ? com.app.platform.dto.SlugAvailabilityResponse.taken(slug) : com.app.platform.dto.SlugAvailabilityResponse.free(slug);
    }

    /** Unfinished = PENDING and either never verified or verified and still waiting for its card (AC1). */
    private static boolean unfinished(Tenant t, TenantSignup su, boolean awaitingCard) {
        return t.getStatus() == TenantStatus.PENDING && su != null && (su.getVerifiedAt() == null || awaitingCard);
    }

    private boolean awaitingCard(long tenantId) {
        return signupBilling != null && signupBilling.setup(tenantId).map(c -> c.awaiting()).orElse(false);
    }

    /**
     * The resend rules applied to a resume (AC1): no code while locked, after {@code max-resends}, or inside the cooldown; never
     * resets the failed-attempt counter. Returns the new plain code or null. Unlike /resend it keeps verified_at and the card token.
     */
    private String issueResumeCode(TenantSignup su, LocalDateTime now) {
        if (su.getLockedUntil() != null && su.getLockedUntil().isAfter(now)) {
            return null;
        }
        if (su.getResendCount() >= props.getMaxResends()) {
            return null;
        }
        LocalDateTime lastSent = su.getLastOtpSentAt() != null ? su.getLastOtpSentAt() : su.getCreatedAt();
        if (lastSent.plusSeconds(props.getResendCooldownSeconds()).isAfter(now)) {
            return null;
        }
        String otp = generateOtp();
        String salt = randomHex(16);
        su.setOtpSalt(salt);
        su.setOtpHash(hashOtp(salt, otp));
        su.setOtpExpiresAt(now.plusMinutes(props.getOtpValidMinutes()));
        su.setResendCount(su.getResendCount() + 1);
        su.setLastOtpSentAt(now);
        signupRepository.saveAndFlush(su);
        return otp;
    }

    private static com.app.exception.ApiCodeException emailRegistered() {
        return new com.app.exception.ApiCodeException(org.springframework.http.HttpStatus.CONFLICT,
                CODE_EMAIL_REGISTERED, EMAIL_REGISTERED_MESSAGE);
    }

    private static com.app.exception.ApiCodeException slugTaken() {
        return new com.app.exception.ApiCodeException(org.springframework.http.HttpStatus.CONFLICT,
                CODE_SLUG_TAKEN, SLUG_TAKEN_MESSAGE);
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
    static com.app.platform.billing.state.BillingInterval requestedInterval(String raw) {
        if (raw == null) {
            return com.app.platform.billing.state.BillingInterval.MONTHLY;
        }
        String v = raw.strip();
        if (v.equalsIgnoreCase("MONTHLY")) {
            return com.app.platform.billing.state.BillingInterval.MONTHLY;
        }
        if (v.equalsIgnoreCase("ANNUAL")) {
            return com.app.platform.billing.state.BillingInterval.ANNUAL;
        }
        throw new com.app.exception.ApiCodeException(org.springframework.http.HttpStatus.BAD_REQUEST,
                CODE_INTERVAL_INVALID, INTERVAL_INVALID_MESSAGE);
    }

    private static com.app.exception.ApiCodeException planUnavailable() {
        return new com.app.exception.ApiCodeException(org.springframework.http.HttpStatus.BAD_REQUEST,
                CODE_PLAN_UNAVAILABLE, PLAN_UNAVAILABLE_MESSAGE);
    }

    // ------------------------------------------------------------------------------------------ verify

    private enum Outcome { OK, WRONG, LOCKED }

    /** {@code consumed} carries the pre-verify OTP state so it can be restored if the executor rejects the job. */
    private record VerifyResult(Outcome outcome, ProvisioningRequest request, Long tenantId, long retryAfter,
                                String[] consumed, LocalDateTime consumedExpiry,
                                com.app.platform.billing.card.SignupBilling.Opened card) {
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
        return afterVerification(slug, tx.execute(s -> doVerify(slug, email, otp)));
    }

    /** The answer of a verify or a resume once its transaction committed: errors, the card step, or the provisioning queue. */
    private OnboardingStatusResponse afterVerification(String slug, VerifyResult r) {
        if (r == null || r.outcome() == Outcome.WRONG) {
            throw new BadRequestException(GENERIC_VERIFY_FAILURE);
        }
        if (r.outcome() == Outcome.LOCKED) {
            throw otpLocked(r.retryAfter());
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
            throw new com.app.exception.RetryAfterApiCodeException(
                    org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, CODE_BUSY, "Onboarding is busy, retry shortly", 30);
        }
        OnboardingStatusResponse accepted = new OnboardingStatusResponse(slug, TenantStatus.PROVISIONING.name(), null, null);
        return cardStepRow(r.tenantId()) ? accepted.withPhase("PROVISIONING", false) : accepted;
    }

    private static com.app.exception.RetryAfterApiCodeException otpLocked(long retryAfter) {
        return new com.app.exception.RetryAfterApiCodeException(
                org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, CODE_OTP_LOCKED,
                "Too many incorrect codes. Try again later.", retryAfter);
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
            throw new com.app.exception.RetryAfterApiCodeException(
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
        VerifyResult check = checkOtp(signup, otp, now);
        return check != null ? check : completeVerification(tenant, signup, now);
    }

    /**
     * The code check shared by verify, resume and abandon (ONE counter, ONE lock per signup, so the endpoints cannot be combined to
     * get more guesses). Null when the code is correct; otherwise WRONG (the failure is counted and saved) or LOCKED.
     */
    private VerifyResult checkOtp(TenantSignup signup, String otp, LocalDateTime now) {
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
        return null;
    }

    /** The code was correct: open the card step (or not), burn the code, mark verified, kill the signup token. */
    private VerifyResult completeVerification(Tenant tenant, TenantSignup signup, LocalDateTime now) {
        com.app.platform.billing.card.SignupBilling.Opened card = signupBilling == null ? null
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
        signup.setSignupTokenHash(null); // SIGNUP-RESUME-01: after the code only the card token or a new code proves the signer
        signupRepository.saveAndFlush(signup);
        ProvisioningRequest pr = new ProvisioningRequest(tenant.getSlug(), tenant.getDisplayName(),
                tenant.getOwnerEmail(), signup.getOwnerFullName(), signup.getPasswordHash());
        return new VerifyResult(Outcome.OK, pr, tenant.getId(), 0, consumed, consumedExpiry, card);
    }

    // ------------------------------------------------------------------------------------------ resume (SIGNUP-RESUME-01)

    /**
     * {@code POST /resume} (onboarding.md 3c): the e-mailed code plus the details the wizard holds. With the correct code the details
     * replace the stored ones (same tenant row, never a second one; the slug is checked again) and the signup continues as after
     * {@code /verify}: never verified -> verified (card step or provisioning); waiting for its card -> a NEW card session.
     *
     * <p>Locks: tenant row, then signup row, then card-setup row (the order of the purge and of provisioning, which claims the tenant
     * row first), so a concurrent resume, abandon, verify, purge or provisioning claim serialises with this one.
     */
    public OnboardingStatusResponse resume(com.app.platform.dto.TenantResumeRequest req) {
        Details d = details(req.slug(), req.displayName(), req.ownerFullName(), req.password(), req.plan(), req.interval());
        String email = normalizeEmail(req.ownerEmail());
        String otp = req.otp() == null ? "" : req.otp().strip();
        VerifyResult r;
        try {
            r = tx.execute(s -> doResume(d, email, otp));
        } catch (DataIntegrityViolationException race) {
            throw slugTaken(); // the slug (or its schema name) was taken concurrently; nothing was written, the code still works
        }
        if (r != null && r.outcome() == Outcome.OK) {
            log.info("Onboarding signup resumed for slug {}", d.slug());
        }
        return afterVerification(d.slug(), r);
    }

    private VerifyResult doResume(Details d, String email, String otp) {
        LocalDateTime now = LocalDateTime.now();
        Long id = tenantRepository.findIdByOwnerEmail(email).orElse(null);
        if (id == null) {
            return new VerifyResult(Outcome.WRONG, null, null, 0);
        }
        // another signup's stale row holding the new slug goes first (never this one), before this tenant is loaded
        tenantRepository.deleteStalePending(d.slug(), "", now.minusMinutes(props.getUnverifiedPendingTtlMinutes()),
                now.minusHours(props.getPendingTtlHours()), id);
        Tenant tenant = tenantRepository.lockById(id).orElse(null);
        TenantSignup signup = tenant == null ? null : signupRepository.findByTenantIdForUpdate(id).orElse(null);
        boolean awaiting = signup != null && signupBilling != null
                && signupBilling.lockSetup(id).map(c -> c.awaiting()).orElse(false);
        if (tenant == null || !unfinished(tenant, signup, awaiting)) {
            return new VerifyResult(Outcome.WRONG, null, null, 0); // gone, or provisioning started: same answer as a wrong code
        }
        VerifyResult check = checkOtp(signup, otp, now);
        if (check != null) {
            return check;
        }
        // the code is correct: from here a refusal throws, so the transaction rolls back and the code stays usable
        if (!d.slug().equals(tenant.getSlug()) && slugHeld(d)) {
            throw slugTaken();
        }
        long planId = planIdFor(d);
        tenant.setSlug(d.slug());
        tenant.setSchemaName(d.schemaName());
        tenant.setDisplayName(d.displayName());
        tenant.setPlanId(planId);
        tenant.setSignupInterval(d.interval());
        tenantRepository.saveAndFlush(tenant);
        signup.setOwnerFullName(d.fullName());
        signup.setPasswordHash(d.passwordHash());
        return completeVerification(tenant, signup, now);
    }

    // ------------------------------------------------------------------------------------------ abandon (SIGNUP-RESUME-01)

    private enum AbandonOutcome { DONE, WRONG, LOCKED, STARTED }

    private record AbandonResult(AbandonOutcome outcome, long retryAfter) {
    }

    /**
     * {@code POST /abandon} ("Start over", onboarding.md 3d): with ONE valid proof (the fresh signup's token, the card-step token, or
     * the e-mailed code) an unfinished signup is deleted at once (tenant, signup row, card session), freeing its e-mail and slug.
     * Never by e-mail alone; refused (409) once provisioning started; a wrong code counts toward the shared lockout.
     */
    public void abandon(com.app.platform.dto.TenantAbandonRequest req) {
        String email = normalizeEmail(req.email());
        String otp = blankToNull(req.otp());
        String signupToken = blankToNull(req.signupToken());
        String cardToken = blankToNull(req.cardSetupToken());
        int proofs = (otp == null ? 0 : 1) + (signupToken == null ? 0 : 1) + (cardToken == null ? 0 : 1);
        if (proofs != 1) {
            throw new BadRequestException(ONE_PROOF_MESSAGE);
        }
        AbandonResult r = tx.execute(s -> doAbandon(email, otp, signupToken, cardToken));
        switch (r == null ? AbandonOutcome.WRONG : r.outcome()) {
            case DONE -> log.info("Onboarding signup abandoned by its owner");
            case LOCKED -> throw otpLocked(r.retryAfter());
            case STARTED -> throw new com.app.exception.ApiCodeException(org.springframework.http.HttpStatus.CONFLICT,
                    CODE_PROVISIONING_STARTED, PROVISIONING_STARTED_MESSAGE);
            default -> throw new BadRequestException(GENERIC_ABANDON_FAILURE);
        }
    }

    private AbandonResult doAbandon(String email, String otp, String signupToken, String cardToken) {
        LocalDateTime now = LocalDateTime.now();
        AbandonResult wrong = new AbandonResult(AbandonOutcome.WRONG, 0);
        Long id = tenantRepository.findIdByOwnerEmail(email).orElse(null);
        Tenant tenant = id == null ? null : tenantRepository.lockById(id).orElse(null);
        if (tenant == null) {
            return wrong;
        }
        TenantSignup signup = signupRepository.findByTenantIdForUpdate(id).orElse(null);
        java.util.Optional<com.app.platform.billing.card.CardSetupRepository.Setup> setup =
                signupBilling == null ? java.util.Optional.empty() : signupBilling.lockSetup(id);
        // ---- the proof
        if (otp != null) {
            if (signup == null) {
                return wrong;
            }
            VerifyResult check = checkOtp(signup, otp, now);
            if (check != null) {
                return new AbandonResult(check.outcome() == Outcome.LOCKED ? AbandonOutcome.LOCKED : AbandonOutcome.WRONG,
                        check.retryAfter());
            }
        } else if (signupToken != null) {
            if (signup == null || signup.getSignupTokenHash() == null || !SIGNUP_TOKEN.matcher(signupToken).matches()
                    || !MessageDigest.isEqual(sha256Hex(signupToken).getBytes(StandardCharsets.UTF_8),
                    signup.getSignupTokenHash().getBytes(StandardCharsets.UTF_8))) {
                return wrong;
            }
        } else {
            Instant nowI = Instant.now();
            if (setup.isEmpty() || setup.get().tokenDigest() == null || !CARD_TOKEN.matcher(cardToken).matches()
                    || setup.get().tokenExpiresAt() == null || !nowI.isBefore(setup.get().tokenExpiresAt())
                    || !com.app.platform.billing.card.CardHasher.constantTimeEquals(setup.get().tokenDigest(),
                    com.app.platform.billing.card.CardHasher.sha256(cardToken))) {
                return wrong;
            }
        }
        // ---- the state, decided under the locks
        if (!unfinished(tenant, signup, setup.map(c -> c.awaiting()).orElse(false))) {
            return new AbandonResult(AbandonOutcome.STARTED, 0);
        }
        if (signupBilling != null) {
            signupBilling.discard(id);
        }
        if (tenantRepository.deletePendingById(id) != 1) { // the signup row goes with it (FK ON DELETE CASCADE)
            return new AbandonResult(AbandonOutcome.STARTED, 0);
        }
        return new AbandonResult(AbandonOutcome.DONE, 0);
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.strip();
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
     *       per-IP/per-email rate limits in the controller. A resume trigger (signup of an unfinished e-mail) obeys the same rules.</li>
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
            eventPublisher.publishEvent(new OwnerSignupOtpEvent(email, otp));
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
        var setup = signupBilling == null ? java.util.Optional.<com.app.platform.billing.card.CardSetupRepository.Setup>empty()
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
            java.util.Optional<String> store = com.app.tenancy.TenantLinkBuilder.subdomainOrigin(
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
        return HexFormat.of().formatHex(randomBytes(bytes));
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }

    static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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
