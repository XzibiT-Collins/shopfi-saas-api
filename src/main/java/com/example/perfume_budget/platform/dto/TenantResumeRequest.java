package com.example.perfume_budget.platform.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * SIGNUP-RESUME-01 {@code POST /resume}: the signup body plus the e-mailed code. The details replace the stored ones only when the
 * code is correct (onboarding.md 3c); field rules are those of {@link TenantSignupRequest}.
 */
public record TenantResumeRequest(
        @NotBlank @Size(min = 3, max = 40) String slug,
        @NotBlank @Size(max = 255) @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "must not contain control characters") String displayName,
        @NotBlank @Email @Size(max = 255) String ownerEmail,
        @NotBlank @Size(max = 255) @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "must not contain control characters") String ownerFullName,
        @NotBlank @Size(min = 8, max = 72) String password,
        String plan,
        String interval,
        @NotBlank @Size(max = 16) String otp) {

    /** Never prints the password or the code. */
    @Override
    public String toString() {
        return "TenantResumeRequest[slug=" + slug + ", plan=" + plan + ", interval=" + interval + ", password=<redacted>, otp=<redacted>]";
    }
}
