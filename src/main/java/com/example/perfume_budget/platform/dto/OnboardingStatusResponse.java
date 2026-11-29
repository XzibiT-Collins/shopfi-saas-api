package com.example.perfume_budget.platform.dto;

import com.example.perfume_budget.platform.billing.card.SignupBilling;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * Public onboarding status. Deliberately carries no owner email, ids or schema name. URLs only when ACTIVE. The five card-step
 * keys (billing.md 5.2) are ADDITIVE and ABSENT (never null, never false) when the card step does not apply:
 * {@code phase}, {@code cardRequired}, and, on the verify response only, {@code cardSetupToken}, {@code cardSetupExpiresAt},
 * {@code cardSetup}. The token is single use and is never printed by {@link #toString()}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OnboardingStatusResponse(String slug, String status, String storefrontUrl, String adminLoginUrl, String phase,
                                       Boolean cardRequired, String cardSetupToken, Instant cardSetupExpiresAt,
                                       SignupBilling.CardSetupView cardSetup) {

    public OnboardingStatusResponse(String slug, String status, String storefrontUrl, String adminLoginUrl) {
        this(slug, status, storefrontUrl, adminLoginUrl, null, null, null, null, null);
    }

    public OnboardingStatusResponse withPhase(String phase, boolean cardRequired) {
        return new OnboardingStatusResponse(slug, status, storefrontUrl, adminLoginUrl, phase, cardRequired, cardSetupToken,
                cardSetupExpiresAt, cardSetup);
    }

    @Override
    public String toString() {
        return "OnboardingStatusResponse[slug=" + slug + ", status=" + status + ", phase=" + phase + "]";
    }
}
