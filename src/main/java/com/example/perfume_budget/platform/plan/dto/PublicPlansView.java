package com.example.perfume_budget.platform.plan.dto;

import java.util.List;

/**
 * {@code GET /platform/onboarding/plans}: public active plans (public shape) plus the catalog. BILL-02: {@code cardRequired} is
 * {@code true} (the key is ABSENT otherwise, so with billing off the body is byte-identical to before) only when billing is enabled, the settings require a card at signup and the active credentials are verified (the
 * signup wizard will show the card step); it is composed per request and never cached with the plan list.
 */
public record PublicPlansView(List<PublicPlanView> plans, List<FeatureView> features,
                              @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                              boolean cardRequired) {

    public PublicPlansView(List<PublicPlanView> plans, List<FeatureView> features) {
        this(plans, features, false);
    }

    public PublicPlansView withCardRequired(boolean required) {
        return new PublicPlansView(plans, features, required);
    }
}
