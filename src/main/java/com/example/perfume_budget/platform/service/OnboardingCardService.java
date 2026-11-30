package com.example.perfume_budget.platform.service;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.card.CardSetupService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;

/**
 * Composes the card step (billing) with the onboarding provisioning worker: after {@link CardSetupService#callbackVerify} the
 * provisioning is queued (a replay inside the window queues it again only while nobody has claimed the tenant). PLATFORM scope.
 */
@Service
@NotPlanGated(reason = "public onboarding card step: never plan-gated")
public class OnboardingCardService {

    public record CardDisplay(String brand, String last4, int expMonth, int expYear, String bank, boolean expiringSoon) {
    }

    /** {@code data} of {@code GET /onboarding/card/callback-verify} (schema CardSetupVerifyView). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VerifyView(String slug, String status, String phase, boolean cardRequired, CardDisplay card, boolean trialGranted) {
    }

    private final CardSetupService cardSetup;
    private final TenantOnboardingService onboarding;
    private final JdbcTemplate jdbc;
    private final BillingClock clock;

    public OnboardingCardService(CardSetupService cardSetup, TenantOnboardingService onboarding, JdbcTemplate jdbc, BillingClock clock) {
        this.cardSetup = cardSetup;
        this.onboarding = onboarding;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public CardSetupService.Checkout initialize(String token, String slug) {
        return cardSetup.initialize(token, slug);
    }

    public VerifyView callbackVerify(String token, String reference) {
        CardSetupService.Verified v = cardSetup.callbackVerify(token, reference);
        if (v.queueProvisioning()) {
            onboarding.startProvisioningAfterCard(v.tenantId());
        }
        String tenantStatus = jdbc.queryForObject("SELECT status FROM master.tenants WHERE id = ?", String.class, v.tenantId());
        String status = switch (tenantStatus) {
            case "ACTIVE" -> "ACTIVE";
            case "FAILED" -> "FAILED";
            default -> "PROVISIONING";
        };
        return new VerifyView(v.slug(), status, status.equals("ACTIVE") ? "READY" : "PROVISIONING", false, display(v.card()), v.trialGranted());
    }

    private CardDisplay display(AuthorizationStore.CardView c) {
        Instant now = clock.now();
        YearMonth thisMonth = YearMonth.from(now.atZone(ZoneOffset.UTC));
        boolean soon = c.expYear() > 0 && c.expMonth() >= 1 && c.expMonth() <= 12
                && !YearMonth.of(c.expYear(), c.expMonth()).isAfter(thisMonth.plusMonths(1));
        return new CardDisplay(c.brand(), c.last4(), c.expMonth(), c.expYear(), c.bank(), soon);
    }
}
