package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.credentials.BillingCredentialRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Security Low 2: a development or test process must never hold the platform's LIVE Paystack keys (the dev controls are
 * unauthenticated and the fake or a local database is not a place for production secrets). When the {@code dev} or
 * {@code test} profile is active (and {@code prod} is not: prod wins) the application REFUSES TO START while the LIVE
 * credentials row has keys stored. The message names the rule, never a value.
 */
@NotPlanGated(reason = "dev/test startup guard on the platform billing credentials; platform code, never plan-gated")
@Component
@Profile("(dev | test) & !prod")
public class DevLiveCredentialsGuard implements ApplicationRunner {

    private final BillingCredentialRepository credentials;

    public DevLiveCredentialsGuard(BillingCredentialRepository credentials) {
        this.credentials = credentials;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (credentials.findById(BillingEnvironment.LIVE).filter(c -> c.isConfigured()).isPresent()) {
            throw new IllegalStateException("Refusing to start: LIVE Paystack credentials are stored but the dev or test profile is active."
                    + " Remove them or run with the production profile.");
        }
    }
}
