package com.example.perfume_budget.platform.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * SIGNUP-RESUME-01 {@code POST /abandon} ("Start over"): the owner e-mail and exactly ONE proof: the {@code signupToken} of the fresh
 * signup, the {@code cardSetupToken} of the card step, or the e-mailed code ({@code otp}). Never deletes by e-mail alone.
 */
public record TenantAbandonRequest(
        @NotBlank @Email @Size(max = 255) String email,
        @Size(max = 16) String otp,
        @Size(max = 100) String signupToken,
        @Size(max = 100) String cardSetupToken) {

    /** Never prints a proof. */
    @Override
    public String toString() {
        return "TenantAbandonRequest[otp=<redacted>, signupToken=<redacted>, cardSetupToken=<redacted>]";
    }
}
