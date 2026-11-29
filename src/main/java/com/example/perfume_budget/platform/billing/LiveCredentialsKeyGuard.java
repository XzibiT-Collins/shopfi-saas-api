package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.credentials.BillingCredentialRepository;
import com.example.perfume_budget.platform.billing.credentials.BillingSecretCipher;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Security Low (BILL-01 review): LIVE money needs a separate {@code billing.encryption.key}. When the LIVE credentials row has
 * a key stored, or the active environment is LIVE, and {@code billing.encryption.key} is blank, the application REFUSES TO
 * START: otherwise the LIVE secret would sit under the platform-key fallback and stop decrypting when the dedicated key is
 * added later. The message names the rule, never a value.
 */
@NotPlanGated(reason = "startup guard on the platform billing credentials; platform code, never plan-gated")
@Component
public class LiveCredentialsKeyGuard implements ApplicationRunner {

    private final BillingCredentialRepository credentials;
    private final BillingSettingsRepository settings;
    private final BillingSecretCipher cipher;

    public LiveCredentialsKeyGuard(BillingCredentialRepository credentials, BillingSettingsRepository settings, BillingSecretCipher cipher) {
        this.credentials = credentials;
        this.settings = settings;
        this.cipher = cipher;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (cipher.hasDedicatedKey()) {
            return;
        }
        boolean liveStored = credentials.findById(BillingEnvironment.LIVE).filter(c -> c.isConfigured()).isPresent();
        boolean liveActive = settings.row().getActiveEnvironment() == BillingEnvironment.LIVE;
        if (liveStored || liveActive) {
            throw new IllegalStateException("Refusing to start: the LIVE Paystack environment is in use but billing.encryption.key is blank."
                    + " LIVE credentials need their own billing.encryption.key (the platform key fallback is not allowed).");
        }
    }
}
