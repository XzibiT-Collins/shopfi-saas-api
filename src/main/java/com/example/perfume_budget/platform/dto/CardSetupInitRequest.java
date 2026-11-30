package com.example.perfume_budget.platform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Body of {@code POST /onboarding/card/initialize} (billing.md 5.3). The e-mail is never taken from the request. */
public record CardSetupInitRequest(@NotBlank @Size(min = 2, max = 40) String slug) {
}
