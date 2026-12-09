package com.app.platform.billing.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.app.notification.MailMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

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

    /** PLAN-07a review L5: the body says WHY there is no free trial (the {@code reason} variable), rendered by the real template. */
    @Test
    void theBody_rendersTheReason_forBothCauses_andNothingForOtherKinds() {
        assertThat(body("FIRST_PAYMENT_REQUIRED", "TRIAL_ALREADY_USED"))
                .contains("A free trial was already used with this e-mail address or card").contains("complete your payment to open it")
                .doesNotContain("TRIAL_ALREADY_USED");
        assertThat(body("FIRST_PAYMENT_REQUIRED", "NO_TRIAL_ON_PLAN"))
                .contains("Your plan does not include a free trial").doesNotContain("NO_TRIAL_ON_PLAN");
        assertThat(body("PAYMENT_FAILED", "NO_TRIAL_ON_PLAN")).doesNotContain("free trial").doesNotContain("first payment");
    }

    /** PLAN-08f (billing.md 7.13.7, 16.2): a free store moved onto a paid plan already existed: the wording says so, not "created". */
    @Test
    void aFreeStoreMovedOntoAPaidPlan_hasItsOwnSubjectAndBody() {
        assertThat(BillingMailService.subject("FIRST_PAYMENT_REQUIRED_PLAN_CHANGED", "Acme"))
                .isEqualTo("Your store moved to a paid plan: complete your payment to reopen it - Acme");
        List<MailMessage> sent = new ArrayList<>();
        mail(sent).send("FIRST_PAYMENT_REQUIRED", "owner@example.com", Map.of("shopName", "Acme", "reason", "PLAN_CHANGED_TO_PAID"));
        assertThat(sent.get(0).subject()).isEqualTo("Your store moved to a paid plan: complete your payment to reopen it - Acme");
        assertThat(sent.get(0).html()).contains("moved from a free plan to a paid plan").contains("Your data is safe")
                .contains("complete your payment to reopen your store").doesNotContain("has been created").doesNotContain("PLAN_CHANGED_TO_PAID");
        // the other reasons keep the signup subject
        sent.clear();
        mail(sent).send("FIRST_PAYMENT_REQUIRED", "owner@example.com", Map.of("shopName", "Acme", "reason", "NO_TRIAL_ON_PLAN"));
        assertThat(sent.get(0).subject()).isEqualTo("Complete your payment to open your store - Acme");
        // the reason alone never changes another kind's subject
        sent.clear();
        mail(sent).send("PAYMENT_FAILED", "owner@example.com", Map.of("shopName", "Acme", "reason", "PLAN_CHANGED_TO_PAID"));
        assertThat(sent.get(0).subject()).doesNotContain("paid plan");
    }

    private static BillingMailService mail(List<MailMessage> sent) {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode("HTML");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        return new BillingMailService(sent::add, engine, "no-reply@localhost", new com.app.config.brand.BrandProperties("Platformname Test"));
    }

    private static String body(String kind, String reason) {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode("HTML");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        List<MailMessage> sent = new ArrayList<>();
        new BillingMailService(sent::add, engine, "no-reply@localhost", new com.app.config.brand.BrandProperties("Platformname Test")).send(kind, "owner@example.com",
                Map.of("shopName", "Acme", "reason", reason));
        return sent.get(0).html();
    }
}
