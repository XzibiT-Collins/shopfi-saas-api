package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.credentials.BillingCredentialRepository;
import com.example.perfume_budget.platform.billing.credentials.CredentialStatus;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import org.springframework.stereotype.Component;

/**
 * billing.md 9.4: with billing off (or no VERIFIED keys for the active environment) every member billing endpoint except the
 * summary answers {@code 409 BILLING_NOT_CONFIGURED}; merging the wave changes nothing for users until the platform switches it on.
 */
@Component
public class MemberBillingGate {

    private final BillingSettingsService settings;
    private final BillingCredentialRepository credentials;

    public MemberBillingGate(BillingSettingsService settings, BillingCredentialRepository credentials) {
        this.settings = settings;
        this.credentials = credentials;
    }

    public boolean usable(BillingSettingsData cfg) {
        return cfg.billingEnabled() && credentials.findById(cfg.activeEnvironment()).map(c -> c.getStatus() == CredentialStatus.VERIFIED).orElse(false);
    }

    /** The current settings, or 409 BILLING_NOT_CONFIGURED. */
    public BillingSettingsData require() {
        BillingSettingsData cfg = settings.current();
        if (!usable(cfg)) {
            throw BillingErrors.billingNotConfigured();
        }
        return cfg;
    }
}
