package com.example.perfume_budget.platform.billing.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** PLAN-07a AC5 (billing.md 16.2): the "payment required to open your store" e-mail, and old queued rows still drain. */
class FirstPaymentMailSubjectTest {

    @Test
    void theFirstPaymentRequiredMail_saysPaymentIsRequiredToOpenTheStore() {
        assertThat(BillingMailService.subject("FIRST_PAYMENT_REQUIRED", "Acme")).isEqualTo("Complete your payment to open your store - Acme");
        assertThat(BillingMailService.subject("FIRST_PAYMENT_REQUIRED", null)).isEqualTo("Complete your payment to open your store");
    }

    @Test
    void aTrialNotGrantedRowQueuedBeforeTheChange_keepsItsSubject() {
        assertThat(BillingMailService.subject("TRIAL_NOT_GRANTED", "Acme")).isEqualTo("Your subscription has started - Acme");
    }
}
