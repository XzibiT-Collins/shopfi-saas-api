package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxDrainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-02 AC7 / billing.md 16: trial reminders through the master outbox: N days before (a setting), "ends today" at 00:00 UTC,
 * deduplicated per (tenant, trial end, N) across rounds, restarts and settings edits, skipped when already past at the start or
 * cancelled, rescheduled when the trial end moves, escaped templates with CR/LF stripped from subjects, the e-mail switch.
 */
class TrialReminderIntegrationTest extends AbstractCardIntegrationTest {

    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired org.thymeleaf.TemplateEngine templates;
    @Autowired com.example.perfume_budget.platform.billing.settings.BillingSettingsService settingsService;
    final java.util.List<com.example.perfume_budget.notification.MailMessage> captured = new java.util.concurrent.CopyOnWriteArrayList<>();
    BillingOutboxDrainer drainer;

    Instant trialEnds;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billremind");
        captured.clear();
        drainer = new BillingOutboxDrainer(jdbc, new com.example.perfume_budget.platform.billing.outbox.BillingMailService(captured::add, templates,
                "billing@platform.test"), settingsService);
        enableBilling();
        // the tenant's trial ends in exactly 5 days at 09:30:00Z
        trialEnds = billingClock.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.DAYS).plus(9, ChronoUnit.HOURS).plus(30, ChronoUnit.MINUTES);
        if (trialEnds.isBefore(billingClock.now().plus(4, ChronoUnit.DAYS))) {
            trialEnds = trialEnds.plus(1, ChronoUnit.DAYS);
        }
        subscription("PAYSTACK", trialEnds, false);
        exec("UPDATE master.tenant_subscriptions SET created_at = ?::timestamptz WHERE tenant_id = ?", billingClock.now().minus(1, ChronoUnit.HOURS).toString(), tenantId);
    }

    private void subscription(String mode, Instant ends, boolean cancel) {
        putSubscription("TRIALING", mode.equals("PAYSTACK") ? "CURRENT" : "NONE", "FULL", mode);
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz, next_billing_at = ?::timestamptz, locked_price_pesewas = 14900, "
                + "cancel_at_period_end = ? WHERE tenant_id = ?", ends.toString(), mode.equals("PAYSTACK") ? ends.toString() : null, cancel, tenantId);
        exec("UPDATE master.tenants SET trial_ends_at = ?::timestamptz WHERE id = ?", ends.toString(), tenantId);
    }

    private long reminders() {
        return scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'TRIAL_REMINDER'", tenantId);
    }

    private void at(Instant t) {
        round.runOnce(t);
    }

    @Test
    void remindersFireAtTheConfiguredDays_eachOnce_acrossManyRoundsAndRestarts() throws Exception {
        at(trialEnds.minus(4, ChronoUnit.DAYS).minusSeconds(1));
        assertThat(reminders()).as("3 days is the first default instant; 4 days out nothing yet").isZero();
        at(trialEnds.minus(3, ChronoUnit.DAYS));
        assertThat(reminders()).isEqualTo(1);
        for (int i = 0; i < 5; i++) {
            at(trialEnds.minus(3, ChronoUnit.DAYS).plusSeconds(60L * i)); // a restart or a second instance: still one
        }
        assertThat(reminders()).isEqualTo(1);
        at(trialEnds.minus(1, ChronoUnit.DAYS));
        assertThat(reminders()).as("the 1 day reminder").isEqualTo(2);
        assertThat(string("SELECT string_agg(dedupe_key, ',' ORDER BY dedupe_key) FROM master.billing_outbox WHERE kind = 'TRIAL_REMINDER'"))
                .isEqualTo("trial-reminder:" + tenantId + ":" + trialEnds.getEpochSecond() + ":1,trial-reminder:" + tenantId + ":" + trialEnds.getEpochSecond() + ":3");
    }

    @Test
    void trialEndsToday_atMidnightUtcOfThatDay_once() throws Exception {
        Instant midnight = trialEnds.truncatedTo(ChronoUnit.DAYS);
        at(midnight.minusSeconds(1));
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'TRIAL_ENDS_TODAY'")).isZero();
        at(midnight);
        at(midnight.plusSeconds(3600));
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'TRIAL_ENDS_TODAY' AND tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void aSettingsEdit_changesOnlyRemindersNotYetCreated_neverResendsOne() throws Exception {
        at(trialEnds.minus(3, ChronoUnit.DAYS));
        assertThat(reminders()).isEqualTo(1);
        setting("trialReminderDaysBefore", List.of(4, 3, 2));
        at(trialEnds.minus(3, ChronoUnit.DAYS).plusSeconds(60));
        // 4 days (new) is sent by this round, 3 is not duplicated, 2 is not due yet
        assertThat(string("SELECT string_agg(split_part(dedupe_key, ':', 4), ',' ORDER BY split_part(dedupe_key, ':', 4)) FROM master.billing_outbox WHERE kind = 'TRIAL_REMINDER'"))
                .isEqualTo("3,4");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'TRIAL_REMINDER' AND dedupe_key LIKE '%:3'")).isEqualTo(1);
    }

    @Test
    void anInstantThatWasAlreadyPastWhenTheSubscriptionBegan_isNeverSentLate() throws Exception {
        // the subscription began 1 day before the end: the 3 days reminder instant precedes its creation
        exec("UPDATE master.tenant_subscriptions SET created_at = ?::timestamptz WHERE tenant_id = ?", trialEnds.minus(1, ChronoUnit.DAYS).minusSeconds(60).toString(), tenantId);
        at(trialEnds.minus(12, ChronoUnit.HOURS));
        assertThat(string("SELECT string_agg(split_part(dedupe_key, ':', 4), ',') FROM master.billing_outbox WHERE kind = 'TRIAL_REMINDER'")).isEqualTo("1");
    }

    @Test
    void cancelledOrAfterTheEnd_noReminder_andAnEditedTrialEndCancelsTheUnsentOnesAndReschedules() throws Exception {
        subscription("PAYSTACK", trialEnds, true);
        at(trialEnds.minus(3, ChronoUnit.DAYS));
        assertThat(reminders()).as("cancelled: no charge reminder").isZero();
        subscription("PAYSTACK", trialEnds, false);
        at(trialEnds.minus(3, ChronoUnit.DAYS));
        assertThat(reminders()).isEqualTo(1);
        // an admin extends the trial by 10 days: the unsent reminder of the old end is cancelled, the new schedule applies
        Instant extended = trialEnds.plus(10, ChronoUnit.DAYS);
        subscription("PAYSTACK", extended, false);
        at(trialEnds.minus(3, ChronoUnit.DAYS).plusSeconds(1));
        assertThat(reminders()).isZero();
        at(extended.minus(3, ChronoUnit.DAYS));
        assertThat(string("SELECT split_part(dedupe_key, ':', 3) FROM master.billing_outbox WHERE kind = 'TRIAL_REMINDER'")).isEqualTo(Long.toString(extended.getEpochSecond()));
        at(extended.plusSeconds(1));
        assertThat(reminders()).as("after the end nothing more").isEqualTo(1);
    }

    @Test
    void aManualTrialWithoutACard_getsTheReminderAskingForOne_noCardVariable() throws Exception {
        subscription("MANUAL", trialEnds, false);
        at(trialEnds.minus(3, ChronoUnit.DAYS));
        assertThat(reminders()).isEqualTo(1);
        assertThat(string("SELECT payload::text FROM master.billing_outbox WHERE kind = 'TRIAL_REMINDER'")).doesNotContain("cardLast4").contains("trialEndsAt").contains("daysLeft");
    }

    @Test
    void thePayloadCarriesCardLast4AndAmountButNoCardDataOrToken() throws Exception {
        storeCard(tenantId, FakeCard.SUCCESS);
        at(trialEnds.minus(3, ChronoUnit.DAYS));
        String payload = string("SELECT payload::text FROM master.billing_outbox WHERE kind = 'TRIAL_REMINDER'");
        assertThat(payload).contains("\"cardLast4\"").contains("4081").contains("\"amount\"").contains("149.00");
        assertThat(payload).doesNotContain("AUTH_").doesNotContain("SIG_").doesNotContain("authorization");
    }

    @Test
    void theMailIsEscapedAndItsSubjectCannotInjectAHeader_andTheEmailSwitchSuppressesOnlyTheMail() throws Exception {
        exec("UPDATE master.tenants SET display_name = ? WHERE id = ?", "Evil <script>alert(1)</script>\r\nBcc: x@evil.test", tenantId);
        at(trialEnds.minus(3, ChronoUnit.DAYS));
        assertThat(drainer.drain(10)).isEqualTo(1);
        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).subject()).doesNotContain("\r").doesNotContain("\n").contains("Your free trial ends soon");
        assertThat(captured.get(0).html()).doesNotContain("<script>").contains("&lt;script&gt;");
        assertThat(captured.get(0).to()).isEqualTo(ownerEmail());
        // the e-mail switch off: the row completes without a send; the banner data is unaffected (state driven)
        at(trialEnds.minus(1, ChronoUnit.DAYS));
        setting("emailEnabled", emailOff());
        captured.clear();
        drainer.drain(10);
        assertThat(captured).isEmpty();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE status = 'DONE' AND kind = 'TRIAL_REMINDER'")).isEqualTo(2);
    }

    private java.util.Map<String, Boolean> emailOff() throws Exception {
        java.util.Map<String, Boolean> m = new java.util.LinkedHashMap<>();
        body(asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(SETTINGS), null)).at("/data/settings/emailEnabled")
                .fields().forEachRemaining(e -> m.put(e.getKey(), !e.getKey().equals("TRIAL_REMINDER") && e.getValue().asBoolean()));
        return m;
    }
}
