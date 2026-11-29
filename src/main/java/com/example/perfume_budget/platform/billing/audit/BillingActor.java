package com.example.perfume_budget.platform.billing.audit;

import com.example.perfume_budget.platform.auth.PlatformPrincipal;

/** Who caused a billing change (billing.md 17.5): SYSTEM, WEBHOOK, MEMBER or PLATFORM_ADMIN. */
public record BillingActor(String type, Long id, String email) {

    public static final BillingActor SYSTEM = new BillingActor("SYSTEM", null, null);
    public static final BillingActor WEBHOOK = new BillingActor("WEBHOOK", null, null);

    public static BillingActor admin(PlatformPrincipal p) {
        return new BillingActor("PLATFORM_ADMIN", p.id(), p.email());
    }

    public static BillingActor member(Long userId, String email) {
        return new BillingActor("MEMBER", userId, email);
    }
}
