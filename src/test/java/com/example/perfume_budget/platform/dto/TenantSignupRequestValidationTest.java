package com.example.perfume_budget.platform.dto;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** API-01 AC3: the bean-validation limits equal the real rules, so OpenAPI-generated types do not under-constrain. */
class TenantSignupRequestValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    private Set<String> invalidFields(String slug, String password) {
        return validator.validate(new TenantSignupRequest(slug, "Shop", "o@shop.test", "Owner", password)).stream()
                .map(v -> v.getPropertyPath().toString()).collect(Collectors.toSet());
    }

    @Test
    void slugMustBeThreeToForty() {
        assertThat(invalidFields("abc", "Correct-Horse-9")).isEmpty();
        assertThat(invalidFields("a".repeat(40), "Correct-Horse-9")).isEmpty();
        assertThat(invalidFields("ab", "Correct-Horse-9")).containsExactly("slug");
        assertThat(invalidFields("a".repeat(41), "Correct-Horse-9")).containsExactly("slug");
    }

    @Test
    void passwordMustBeEightToSeventyTwo() {
        assertThat(invalidFields("abc", "12345678")).isEmpty();
        assertThat(invalidFields("abc", "x".repeat(72))).isEmpty();
        assertThat(invalidFields("abc", "1234567")).containsExactly("password");
        assertThat(invalidFields("abc", "x".repeat(73))).containsExactly("password");
    }

    /**
     * PLAN-01 / Security requirement 3, as amended by PLAN-08h (owner 2026-12-04): the public signup body may name a plan CODE and an
     * interval, nothing else about the subscription (no price, status, trial or subscription field: the server derives all of them from
     * its catalog); the saga input has none of them.
     */
    @org.junit.jupiter.api.Test
    void signupAndProvisioningRequestsHaveNoClientPriceStatusOrTrialField_onlyAPlanCodeAndAnInterval() {
        java.util.List<String> signup = new java.util.ArrayList<>();
        for (java.lang.reflect.RecordComponent rc : TenantSignupRequest.class.getRecordComponents()) {
            signup.add(rc.getName());
            if (!rc.getName().equals("plan")) {
                org.assertj.core.api.Assertions.assertThat(rc.getName().toLowerCase(java.util.Locale.ROOT)).as("TenantSignupRequest." + rc.getName())
                        .doesNotContain("plan").doesNotContain("status").doesNotContain("trial").doesNotContain("subscription")
                        .doesNotContain("price").doesNotContain("amount");
            }
            if (rc.getName().equals("plan") || rc.getName().equals("interval")) {
                org.assertj.core.api.Assertions.assertThat(rc.getType()).as("a code, never a plan object or id").isEqualTo(String.class);
            }
        }
        org.assertj.core.api.Assertions.assertThat(signup).contains("plan", "interval");
        for (java.lang.reflect.RecordComponent rc : com.example.perfume_budget.tenancy.ProvisioningRequest.class.getRecordComponents()) {
            org.assertj.core.api.Assertions.assertThat(rc.getName().toLowerCase(java.util.Locale.ROOT))
                    .as("ProvisioningRequest." + rc.getName())
                    .doesNotContain("plan").doesNotContain("status").doesNotContain("trial").doesNotContain("subscription");
        }
    }
}
