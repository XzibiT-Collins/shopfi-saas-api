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
import java.util.Map;

/**
 * Composes the card step (billing) with the onboarding provisioning worker: after {@link CardSetupService#callbackVerify} the
 * provisioning is queued (a replay inside the window queues it again only while nobody has claimed the tenant). PLATFORM scope.
 */
@Service
@NotPlanGated(reason = "public onboarding card step: never plan-gated")
public class OnboardingCardService {

    public record CardDisplay(String brand, String last4, int expMonth, int expYear, String bank, boolean expiringSoon) {
    }

    /**
     * {@code data} of {@code GET /onboarding/card/callback-verify} (schema CardSetupVerifyView). PLAN-07a: {@code trialGranted} is
     * true only when a free trial of at least one day starts (false when oneTrialPerCard withheld it AND when the plan has none);
     * {@code firstPaymentRequired} is its negation: the store opens LOCKED until the member pays (billing.md 5.4, 7.13).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VerifyView(String slug, String status, String phase, boolean cardRequired, CardDisplay card, boolean trialGranted,
                             boolean firstPaymentRequired) {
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
        // the plan the store is created with: 0 trial days means pay first whatever the trial marks say (PLAN-07a)
        // (a free plan has nothing to pay: it opens at once, billing.md 5.5 item 3)
        Map<String, Object> plan = jdbc.queryForMap("SELECT p.trial_days, p.monthly_price_pesewas FROM master.plans p "
                + "JOIN master.tenants t ON t.plan_id = p.id WHERE t.id = ?", v.tenantId());
        int planTrialDays = ((Number) plan.get("trial_days")).intValue();
        long price = ((Number) plan.get("monthly_price_pesewas")).longValue();
        boolean trial = v.trialGranted() && planTrialDays > 0;
        return new VerifyView(v.slug(), status, status.equals("ACTIVE") ? "READY" : "PROVISIONING", false, display(v.card()), trial,
                !trial && price > 0);
    }

    private CardDisplay display(AuthorizationStore.CardView c) {
        Instant now = clock.now();
        YearMonth thisMonth = YearMonth.from(now.atZone(ZoneOffset.UTC));
        boolean soon = c.expYear() > 0 && c.expMonth() >= 1 && c.expMonth() <= 12
                && !YearMonth.of(c.expYear(), c.expMonth()).isAfter(thisMonth.plusMonths(1));
        return new CardDisplay(c.brand(), c.last4(), c.expMonth(), c.expYear(), c.bank(), soon);
    }
}
