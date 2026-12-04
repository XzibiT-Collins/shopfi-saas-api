package com.example.perfume_budget.platform.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record TenantSignupRequest(
        @NotBlank @Size(min = 3, max = 40) String slug, // API-01 AC3: the real slug rule (TenantSlugs 3-40)
        @NotBlank @Size(max = 255) @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "must not contain control characters") String displayName,
        @NotBlank @Email @Size(max = 255) String ownerEmail,
        @NotBlank @Size(max = 255) @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "must not contain control characters") String ownerFullName,
        @NotBlank @Size(min = 8, max = 72) String password, // API-01 AC3: 8..72 (BCrypt); the 72-BYTE rule stays in the service
        String plan,
        String interval) {
    // PLAN-08h (owner 2026-12-04, reverses O1; onboarding.md 3): `plan` is the optional CODE of the chosen plan and `interval`
    // MONTHLY | ANNUAL; both are validated by the service against the plans the sign-up offers (400 with a code, never another
    // plan). There is still no status, trial, price or plan-id field: those come from the server catalog only.

    /** An old client: no plan (the default sign-up plan), monthly. */
    public TenantSignupRequest(String slug, String displayName, String ownerEmail, String ownerFullName, String password) {
        this(slug, displayName, ownerEmail, ownerFullName, password, null, null);
    }

    /** Never prints the password. */
    @Override
    public String toString() {
        return "TenantSignupRequest[slug=" + slug + ", plan=" + plan + ", interval=" + interval + ", password=<redacted>]";
    }
}
