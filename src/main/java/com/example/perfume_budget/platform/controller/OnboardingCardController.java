package com.example.perfume_budget.platform.controller;

import com.example.perfume_budget.dto.CustomApiResponse;
import com.example.perfume_budget.exception.BadRequestException;
import com.example.perfume_budget.platform.billing.card.CardHasher;
import com.example.perfume_budget.platform.billing.card.CardSetupService;
import com.example.perfume_budget.platform.dto.CardSetupInitRequest;
import com.example.perfume_budget.platform.service.OnboardingCardService;
import com.example.perfume_budget.platform.service.OnboardingRateLimiter;
import com.example.perfume_budget.security.ClientIps;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The public card step of the signup (billing.md 5.3, 5.4): hosted checkout only, no card data ever reaches this server. The
 * setup token travels ONLY in the {@code X-Card-Setup-Token} header (a request that carries it in the query string is refused),
 * is stored as SHA-256 and is never logged. Every response is {@code Cache-Control: no-store}.
 */
@Tag(name = "Tenant onboarding", description = "Card step of the signup. Contract: docs/api/billing.md section 5. 429 carries Retry-After.")
@RestController
@RequestMapping("/api/v1/platform/onboarding/card")
@RequiredArgsConstructor
public class OnboardingCardController {

    static final String TOKEN_HEADER = "X-Card-Setup-Token";

    private final OnboardingCardService service;
    private final OnboardingRateLimiter limiter;

    @Operation(summary = "Start the hosted checkout of the card verification hold (token-gated)")
    @ApiResponse(responseCode = "200", description = "Hosted checkout URL (allow-listed host) and the reference")
    @ApiResponse(responseCode = "404", description = "Token unknown, expired, replayed or of another signup (one body)", content = @Content)
    @ApiResponse(responseCode = "409", description = "BILLING_NOT_CONFIGURED", content = @Content)
    @ApiResponse(responseCode = "429", description = "Rate limit or the per-e-mail daily cap (Retry-After)", content = @Content)
    @ApiResponse(responseCode = "503", description = "CARD_SETUP_PAUSED or PROVIDER_UNAVAILABLE", content = @Content)
    @PostMapping("/initialize")
    public ResponseEntity<CustomApiResponse<CardSetupService.Checkout>> initialize(
            @io.swagger.v3.oas.annotations.Parameter(description = "Single-use card setup token", schema = @io.swagger.v3.oas.annotations.media.Schema(type = "string"))
            @RequestHeader(value = TOKEN_HEADER, required = false) com.example.perfume_budget.platform.billing.card.SetupToken setupToken, @Valid @RequestBody CardSetupInitRequest request,
            HttpServletRequest http) {
        rejectTokenInQuery(http);
        String token = setupToken == null ? null : setupToken.value();
        limiter.checkCardInitIp(ClientIps.rateLimitKey(http));
        limiter.checkCardInitToken(digest(token));
        return noStore(CustomApiResponse.success(service.initialize(token, request.slug())));
    }

    @Operation(summary = "Verify the authorization after the hosted checkout, store the card and continue provisioning (token-gated)")
    @ApiResponse(responseCode = "200", description = "New phase, card display data, trialGranted, firstPaymentRequired. Idempotent for 15 minutes after a success")
    @ApiResponse(responseCode = "400", description = "CARD_AUTH_FAILED with retryAllowed and a reason", content = @Content)
    @ApiResponse(responseCode = "404", description = "Token unknown, expired, replayed or of another signup (one body)", content = @Content)
    @ApiResponse(responseCode = "409", description = "BILLING_NOT_CONFIGURED", content = @Content)
    @ApiResponse(responseCode = "429", description = "Rate limit (Retry-After)", content = @Content)
    @ApiResponse(responseCode = "503", description = "PROVIDER_UNAVAILABLE", content = @Content)
    @GetMapping("/callback-verify")
    public ResponseEntity<CustomApiResponse<OnboardingCardService.VerifyView>> callbackVerify(
            @io.swagger.v3.oas.annotations.Parameter(description = "Single-use card setup token", schema = @io.swagger.v3.oas.annotations.media.Schema(type = "string"))
            @RequestHeader(value = TOKEN_HEADER, required = false) com.example.perfume_budget.platform.billing.card.SetupToken setupToken, @RequestParam("reference") String reference,
            HttpServletRequest http) {
        if ("HEAD".equalsIgnoreCase(http.getMethod())) { // a HEAD must never run the side effects of the GET (Security S-L1)
            throw new com.example.perfume_budget.exception.ApiCodeException(org.springframework.http.HttpStatus.METHOD_NOT_ALLOWED,
                    "METHOD_NOT_ALLOWED", "Use GET.");
        }
        rejectTokenInQuery(http);
        String token = setupToken == null ? null : setupToken.value();
        limiter.checkCardVerifyIp(ClientIps.rateLimitKey(http));
        limiter.checkCardInitToken(digest(token));
        return noStore(CustomApiResponse.success(service.callbackVerify(token, reference)));
    }

    private static String digest(String token) {
        return CardHasher.sha256(token == null ? "" : token);
    }

    /** 21 item 22: the token is accepted only in the header; one seen in the query string is refused before anything else. */
    private static void rejectTokenInQuery(HttpServletRequest http) {
        String q = http.getQueryString();
        if (q != null && (q.contains("cst_") || q.toLowerCase(java.util.Locale.ROOT).contains("cardsetuptoken")
                || q.toLowerCase(java.util.Locale.ROOT).contains("x-card-setup-token"))) {
            throw new BadRequestException("The card setup token is accepted only in the X-Card-Setup-Token header.");
        }
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
