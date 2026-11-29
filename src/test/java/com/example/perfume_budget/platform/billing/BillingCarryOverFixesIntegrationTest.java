package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.credentials.BillingSecretCipher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The review lows carried into BILL-01b: LIVE credentials need a dedicated key (PUT refused, startup refused). */
class BillingCarryOverFixesIntegrationTest extends AbstractBillingIntegrationTest {

    @Autowired com.example.perfume_budget.platform.billing.credentials.BillingCredentialRepository credentialRepository;
    @Autowired com.example.perfume_budget.platform.billing.settings.BillingSettingsRepository settingsRepository;

    private BillingSecretCipher cipherWithoutDedicatedKey() {
        return new BillingSecretCipher(new MockEnvironment().withProperty("platform.encryption.key", "platform-key-for-unit-tests-0123456789"));
    }

    @Test
    void putCredentialsLive_isRefusedWhileTheDedicatedKeyIsBlank_andNothingIsStored() throws Exception {
        org.springframework.core.env.ConfigurableEnvironment env = (org.springframework.core.env.ConfigurableEnvironment)
                org.springframework.test.util.ReflectionTestUtils.getField(cipher, "env");
        var sources = env.getPropertySources();
        sources.addFirst(new org.springframework.core.env.MapPropertySource("test-blank-billing-key-live", java.util.Map.of("billing.encryption.key", "")));
        try {
            var r = putCredentials("live", LIVE_PK, LIVE_SK);
            assertThat(r.getStatus()).isEqualTo(400);
            assertThat(r.getContentAsString()).contains("billing.encryption.key").doesNotContain(LIVE_SK);
            assertThat(scalar("SELECT count(*) FROM master.billing_paystack_credentials WHERE environment = 'LIVE' AND secret_key_encrypted IS NOT NULL")).isZero();
            // TEST is not money: still allowed without the dedicated key
            assertThat(putCredentials("test", TEST_PK, TEST_SK).getStatus()).isEqualTo(200);
        } finally {
            sources.remove("test-blank-billing-key-live");
        }
        // with the dedicated key configured LIVE is accepted
        assertThat(putCredentials("live", LIVE_PK, LIVE_SK).getStatus()).isEqualTo(200);
    }

    @Test
    void startupIsRefused_whenLiveIsInUseWithoutTheDedicatedKey_butNotOtherwise() {
        LiveCredentialsKeyGuard blank = new LiveCredentialsKeyGuard(credentialRepository, settingsRepository, cipherWithoutDedicatedKey());
        blank.run(new DefaultApplicationArguments()); // nothing live: fine
        exec("UPDATE master.billing_settings SET active_environment = 'LIVE'");
        assertThatThrownBy(() -> blank.run(new DefaultApplicationArguments())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("billing.encryption.key").hasMessageContaining("LIVE");
        // the same state with the dedicated key configured starts
        new LiveCredentialsKeyGuard(credentialRepository, settingsRepository, cipher).run(new DefaultApplicationArguments());
        exec("UPDATE master.billing_settings SET active_environment = 'TEST'");
        blank.run(new DefaultApplicationArguments());
    }
}
