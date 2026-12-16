package com.app.platform.controller;

import com.app.dto.CustomApiResponse;
import com.app.platform.dto.OnboardingStatusResponse;
import com.app.platform.dto.StoreLookupRequest;
import com.app.platform.service.StoreLookupService;
import com.app.platform.dto.TenantResendRequest;
import com.app.security.ClientIps;
import com.app.platform.dto.TenantSignupRequest;
import com.app.platform.dto.TenantVerifyRequest;
import com.app.platform.service.OnboardingRateLimiter;
import com.app.platform.service.TenantOnboardingService;
import com.app.platform.plan.dto.PublicPlansView;
import com.app.platform.plan.service.PublicPlanCache;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import java.time.Duration;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Public self-service onboarding. permitAll in SecurityConfig; per-IP and per-email rate limited. */
@Tag(name = "Tenant onboarding", description = "Public self-service signup. Contract: docs/api/onboarding.md. Error bodies are the CustomApiResponse envelope; 429 carries Retry-After (seconds).")
@RestController
@RequestMapping("/api/v1/platform/onboarding")
@RequiredArgsConstructor
public class TenantOnboardingController {

    private final TenantOnboardingService service;
    private final OnboardingRateLimiter limiter;
    private final StoreLookupService storeLookup;
    private final PublicPlanCache publicPlans;
    private final com.app.platform.billing.card.SignupBilling signupBilling;

    @Operation(summary = "Start onboarding: create a PENDING tenant and e-mail a 6-digit code, or find the e-mail's unfinished signup")
    @ApiResponse(responseCode = "201", description = "Signup accepted, status PENDING, with the signupToken (proof for /abandon)")
    @ApiResponse(responseCode = "200", description = "SIGNUP-RESUME-01: the e-mail has an unfinished signup; phase RESUME_REQUIRED, continue with /resume and the e-mailed code")
    @ApiResponse(responseCode = "400", description = "Validation failure, bad or reserved slug, weak password", content = @Content)
    @ApiResponse(responseCode = "409", description = "SIGNUP_EMAIL_REGISTERED (the e-mail has a shop) or SIGNUP_SLUG_TAKEN", content = @Content)
    @ApiResponse(responseCode = "429", description = "Rate limited (Retry-After)", content = @Content)
    @PostMapping("/signup")
    public ResponseEntity<CustomApiResponse<OnboardingStatusResponse>> signup(
            @Valid @RequestBody TenantSignupRequest request, HttpServletRequest http) {
        limiter.checkSignupIp(ClientIps.rateLimitKey(http));
        limiter.checkSignupEmail(request.ownerEmail());
        OnboardingStatusResponse r = service.signup(request);
        if (TenantOnboardingService.PHASE_RESUME_REQUIRED.equals(r.phase())) {
            return ResponseEntity.ok(CustomApiResponse.success(TenantOnboardingService.RESUME_MESSAGE, r));
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(CustomApiResponse.success("Verification code sent", r));
    }

    /** SIGNUP-RESUME-01 (onboarding.md 3c). Shares the verify-ip and verify-email buckets with /verify (one guess budget). */
    @Operation(summary = "Resume an unfinished signup: the e-mailed code plus the signup details, which replace the stored ones only when the code is correct")
    @ApiResponse(responseCode = "202", description = "Code accepted: provisioning queued, or the card step with a new card session (as /verify)")
    @ApiResponse(responseCode = "400", description = "Invalid, expired or used code, no unfinished signup for the e-mail (generic); validation, plan or interval codes", content = @Content)
    @ApiResponse(responseCode = "409", description = "SIGNUP_SLUG_TAKEN: the code is correct but the slug is taken; the code is not used up", content = @Content)
    @ApiResponse(responseCode = "429", description = "OTP_LOCKED, ONBOARDING_BUSY or rate limited (Retry-After)", content = @Content)
    @PostMapping("/resume")
    public ResponseEntity<CustomApiResponse<OnboardingStatusResponse>> resume(
            @Valid @RequestBody com.app.platform.dto.TenantResumeRequest request, HttpServletRequest http) {
        limiter.checkVerifyIp(ClientIps.rateLimitKey(http));
        limiter.checkVerifyEmail(request.ownerEmail());
        OnboardingStatusResponse r = service.resume(request);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(CustomApiResponse.success(verifyMessage(r), r));
    }

    /** SIGNUP-RESUME-01 (onboarding.md 3d). Shares the verify-ip and verify-email buckets with /verify (one guess budget). */
    @Operation(summary = "Abandon an unfinished signup (Start over) with one proof: signupToken, cardSetupToken or the e-mailed code")
    @ApiResponse(responseCode = "200", description = "Signup deleted; its e-mail and slug are free at once")
    @ApiResponse(responseCode = "400", description = "Not exactly one proof, or the proof is wrong or expired, or no signup (generic)", content = @Content)
    @ApiResponse(responseCode = "409", description = "SIGNUP_PROVISIONING_STARTED: the proof is valid but the shop is already being set up", content = @Content)
    @ApiResponse(responseCode = "429", description = "OTP_LOCKED or rate limited (Retry-After)", content = @Content)
    @PostMapping("/abandon")
    public ResponseEntity<CustomApiResponse<Void>> abandon(
            @Valid @RequestBody com.app.platform.dto.TenantAbandonRequest request, HttpServletRequest http) {
        limiter.checkVerifyIp(ClientIps.rateLimitKey(http));
        limiter.checkVerifyEmail(request.email());
        service.abandon(request);
        return ResponseEntity.ok(CustomApiResponse.success(TenantOnboardingService.ABANDONED_MESSAGE, null));
    }

    @Operation(summary = "Verify the e-mail code and start provisioning")
    @ApiResponse(responseCode = "202", description = "Code accepted, provisioning queued (status PROVISIONING)")
    @ApiResponse(responseCode = "400", description = "Invalid, expired, used or mismatching code (generic)", content = @Content)
    @ApiResponse(responseCode = "429", description = "Rate limited or OTP lockout (Retry-After)", content = @Content)
    @PostMapping("/verify")
    public ResponseEntity<CustomApiResponse<OnboardingStatusResponse>> verify(
            @Valid @RequestBody TenantVerifyRequest request, HttpServletRequest http) {
        limiter.checkVerifyIp(ClientIps.rateLimitKey(http));
        limiter.checkVerifyEmail(request.email());
        OnboardingStatusResponse r = service.verify(request);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(CustomApiResponse.success(verifyMessage(r), r));
    }

    private static String verifyMessage(OnboardingStatusResponse r) {
        return "AWAITING_CARD".equals(r.phase())
                ? (r.cardSetup() != null && r.cardSetup().trialEligible() ? "Card required to start the trial" : "Card required to start the subscription")
                : "Provisioning started";
    }

    @Operation(summary = "Poll the onboarding status (PENDING, PROVISIONING, ACTIVE, FAILED)")
    @ApiResponse(responseCode = "200", description = "Current status; URLs present only when ACTIVE")
    @ApiResponse(responseCode = "400", description = "Missing slug parameter", content = @Content)
    @ApiResponse(responseCode = "404", description = "Unknown, malformed or suspended tenant", content = @Content)
    @ApiResponse(responseCode = "429", description = "Rate limited (Retry-After)", content = @Content)
    @GetMapping("/status")
    public ResponseEntity<CustomApiResponse<OnboardingStatusResponse>> status(
            @RequestParam("slug") String slug, HttpServletRequest http) {
        limiter.checkStatusIp(ClientIps.rateLimitKey(http));
        return ResponseEntity.ok(CustomApiResponse.success(service.status(slug)));
    }

    /**
     * SLUG-01 (onboarding.md section 5c): is this store address free right now? Always 200 with {slug, available, reason}; the
     * per-IP limit is spent BEFORE the lookup, on every call, so a 429 says nothing about the slug. Never cached (no-store):
     * the answer changes as signups come and go.
     */
    @Operation(summary = "Is this store address (slug) free? Same rules and uniqueness check as POST /signup (onboarding.md section 5c)",
            description = "Public, no auth. Always 200 with data {slug, available, reason}: reason is null when available, else TAKEN "
                    + "(a tenant or an unfinished signup holds the slug or its schema name), RESERVED or INVALID (slug is then null). "
                    + "Nothing about the holder is returned. Cache-Control: no-store. Rate limited per client IP (slug-availability-ip, "
                    + "10 per 60 s by default).")
    @ApiResponse(responseCode = "200", description = "The answer; Cache-Control: no-store")
    @ApiResponse(responseCode = "429", description = "Rate limited per client IP (Retry-After)", content = @Content)
    @GetMapping("/slug-availability")
    public ResponseEntity<CustomApiResponse<com.app.platform.dto.SlugAvailabilityResponse>> slugAvailability(
            @io.swagger.v3.oas.annotations.Parameter(description = "The store address as typed; trimmed and lower-cased by the server")
            @RequestParam(value = "slug", required = false) String slug, HttpServletRequest http) {
        limiter.checkSlugAvailabilityIp(ClientIps.rateLimitKey(http));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(CustomApiResponse.success(service.slugAvailability(slug)));
    }

    /**
     * PLAN-01 public plan list (docs/api/plans.md section 12): public AND active plans in display order, the PUBLIC shape
     * only (no version, admins or tenant counts), plus the feature catalog. No tenant, no cookie (sets none), served from
     * a short in-process cache (at most 60 s stale), per-IP rate limited ({@code plans-ip}).
     */
    @Operation(summary = "Public active plans for the pricing page and the signup wizard (PLAN-03 contract, plans.md section 12)")
    @ApiResponse(responseCode = "200", description = "Public active plans (may be an empty list) and the feature catalog; Cache-Control: public, max-age=60")
    @ApiResponse(responseCode = "429", description = "Rate limited (Retry-After)", content = @Content)
    @GetMapping("/plans")
    public ResponseEntity<CustomApiResponse<PublicPlansView>> plans(HttpServletRequest http) {
        limiter.checkPlansIp(ClientIps.rateLimitKey(http));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(60)).cachePublic())
                .header(HttpHeaders.VARY, HttpHeaders.ORIGIN)
                .body(CustomApiResponse.success(publicPlans.get().withCardRequired(signupBilling.cardRequiredNow())));
    }

    /** Enumeration-safe: always 202 with the same body, whether or not a resendable signup exists. */
    @Operation(summary = "Request a fresh code (enumeration-safe: always 202 with the same body)")
    @ApiResponse(responseCode = "202", description = "Always returned when the request is well-formed and not rate limited")
    @ApiResponse(responseCode = "400", description = "Validation failure", content = @Content)
    @ApiResponse(responseCode = "429", description = "Rate limited (Retry-After)", content = @Content)
    @PostMapping("/resend")
    public ResponseEntity<CustomApiResponse<Void>> resend(
            @Valid @RequestBody TenantResendRequest request, HttpServletRequest http) {
        limiter.checkResendIp(ClientIps.rateLimitKey(http));
        limiter.checkResendEmail(request.email());
        service.resend(request);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(CustomApiResponse.success(TenantOnboardingService.RESEND_MESSAGE, null));
    }

    /**
     * API-RD-04 "Find your store". Never says whether the store exists: always 202 with the same body for a known,
     * unknown, malformed, not-yet-active or suspended name. When an ACTIVE store matches, its owner is e-mailed the
     * sign-in link (to the owner address on record only).
     */
    @Operation(summary = "Find your store (non-enumerating: always 202 with the same body; the owner is e-mailed the sign-in link)")
    @ApiResponse(responseCode = "202", description = "Always returned when the request is well-formed and not rate limited")
    @ApiResponse(responseCode = "400", description = "Validation failure (missing or over-long slug)", content = @Content)
    @ApiResponse(responseCode = "429", description = "Rate limited per IP or per store name (Retry-After)", content = @Content)
    @PostMapping("/find-store")
    public ResponseEntity<CustomApiResponse<Void>> findStore(
            @Valid @RequestBody StoreLookupRequest request, HttpServletRequest http) {
        limiter.checkFindStoreIp(ClientIps.rateLimitKey(http));
        limiter.checkFindStoreSlug(request.slug());
        storeLookup.requestLoginLink(request.slug());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(CustomApiResponse.success(StoreLookupService.MESSAGE, null));
    }
}
