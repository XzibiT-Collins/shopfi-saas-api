package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.credentials.BillingCredential;
import com.example.perfume_budget.platform.billing.credentials.BillingCredentialRepository;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Security Low 2: a dev or test process refuses to start while the LIVE Paystack keys are stored; prod wins. */
class DevLiveCredentialsGuardTest {

    private static BillingCredentialRepository repo(boolean liveConfigured) {
        BillingCredentialRepository r = Mockito.mock(BillingCredentialRepository.class);
        BillingCredential live = new BillingCredential();
        live.setEnvironment(BillingEnvironment.LIVE);
        if (liveConfigured) {
            live.setSecretKeyEncrypted("v1:x");
        }
        Mockito.when(r.findById(BillingEnvironment.LIVE)).thenReturn(Optional.of(live));
        return r;
    }

    @Test
    void startsWhenLiveIsUnset_refusesWhenLiveKeysAreStored() {
        new DevLiveCredentialsGuard(repo(false)).run(null);
        assertThatThrownBy(() -> new DevLiveCredentialsGuard(repo(true)).run(null)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("LIVE Paystack credentials");
    }

    @Configuration
    static class Cfg {
        @Bean BillingCredentialRepository repository() { return repo(true); }
        @Bean DevLiveCredentialsGuard guard(BillingCredentialRepository r) { return new DevLiveCredentialsGuard(r); }
    }

    @Test
    void theGuardIsActiveUnderDevAndTestOnly_neverUnderProdOrWithNoProfile() {
        // @Profile is evaluated on the class when it is a scanned component: register it as one here
        for (String[] profiles : new String[][]{{"dev"}, {"test"}}) {
            new ApplicationContextRunner().withUserConfiguration(Beans.class, DevLiveCredentialsGuard.class)
                    .withInitializer(c -> c.getEnvironment().setActiveProfiles(profiles))
                    .run(ctx -> assertThat(ctx).hasSingleBean(DevLiveCredentialsGuard.class));
        }
        for (String[] profiles : new String[][]{{}, {"prod"}, {"prod", "dev"}, {"staging"}}) {
            new ApplicationContextRunner().withUserConfiguration(Beans.class, DevLiveCredentialsGuard.class)
                    .withInitializer(c -> c.getEnvironment().setActiveProfiles(profiles))
                    .run(ctx -> assertThat(ctx).doesNotHaveBean(DevLiveCredentialsGuard.class));
        }
    }

    @Configuration
    static class Beans {
        @Bean BillingCredentialRepository repository() { return repo(true); }
    }
}
