package com.example.perfume_budget.platform.billing.outbox;

import com.example.perfume_budget.notification.MailMessage;
import com.example.perfume_budget.notification.MailTransport;
import com.example.perfume_budget.platform.billing.AbstractLedgerIntegrationTest;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.thymeleaf.TemplateEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AC8 / billing.md 16.1: the master outbox: same-transaction enqueue, delivered once, retry, escaped templates, no header injection. */
class BillingOutboxIntegrationTest extends AbstractLedgerIntegrationTest {

    @Autowired BillingOutboxService outbox;
    @Autowired JdbcTemplate jdbc;
    @Autowired TemplateEngine templates;
    @Autowired BillingSettingsService settings;
    @Autowired PlatformTransactionManager txm;

    private final List<MailMessage> sent = new CopyOnWriteArrayList<>();
    private boolean failSends;

    private BillingOutboxDrainer drainer() {
        MailTransport t = m -> {
            if (failSends) {
                throw new IllegalStateException("smtp down");
            }
            sent.add(m);
        };
        return new BillingOutboxDrainer(jdbc, new BillingMailService(t, templates, "billing@platform.test"), settings);
    }

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billoutbox");
        sent.clear();
        failSends = false;
    }

    private boolean enqueue(NotificationKind k, String key, Map<String, String> vars) {
        return new TransactionTemplate(txm).execute(s -> outbox.enqueue(k, key, tenantId, vars));
    }

    @Test
    void enqueueRequiresTheCallersTransaction_andARollbackLeavesNoMail() {
        assertThatThrownBy(() -> outbox.enqueue(NotificationKind.PAYMENT_SUCCEEDED, "k", tenantId, Map.of())).isInstanceOf(
                org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> new TransactionTemplate(txm).executeWithoutResult(s -> {
            outbox.enqueue(NotificationKind.PAYMENT_SUCCEEDED, "rolled-back", tenantId, Map.of());
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox")).isZero();
    }

    @Test
    void aRowIsUniqueByKindAndDedupeKey_andIsSentOnceToTheOwner() {
        assertThat(enqueue(NotificationKind.PAYMENT_SUCCEEDED, "payment-succeeded:1", Map.of("shopName", "Acme", "amount", "399.00"))).isTrue();
        assertThat(enqueue(NotificationKind.PAYMENT_SUCCEEDED, "payment-succeeded:1", Map.of("shopName", "Acme"))).isFalse();
        BillingOutboxDrainer d = drainer();
        assertThat(d.drain(10)).isEqualTo(1);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).to()).isEqualTo(ownerEmail());
        assertThat(sent.get(0).subject()).isEqualTo("Payment received - Acme");
        assertThat(sent.get(0).html()).contains("Acme").contains("399.00");
        assertThat(d.drain(10)).as("DONE: never again").isZero();
        assertThat(string("SELECT status FROM master.billing_outbox")).isEqualTo("DONE");
    }

    @Test
    void aCommittedRowThatWasNeverSent_isDeliveredOnceByAFreshDrainer_afterARestart() {
        enqueue(NotificationKind.ACCESS_RESTRICTED, "access-restricted:1", Map.of("shopName", "Acme"));
        // "kill between commit and send": no drainer ever ran; a brand new instance picks it up
        assertThat(drainer().drain(10)).isEqualTo(1);
        assertThat(drainer().drain(10)).isZero();
        assertThat(sent).hasSize(1);
    }

    @Test
    void aClaimedRowWithALiveLease_isNotSentTwice_anExpiredLeaseIsReclaimed() {
        enqueue(NotificationKind.PAYMENT_FAILED, "payment-failed:1", Map.of());
        exec("UPDATE master.billing_outbox SET status = 'SENDING', attempts = 1, next_attempt_at = now() + interval '4 minutes'");
        assertThat(drainer().drain(10)).isZero();
        exec("UPDATE master.billing_outbox SET next_attempt_at = now() - interval '1 second'");
        assertThat(drainer().drain(10)).isEqualTo(1);
    }

    @Test
    void aFailedSend_isRetriedWithBackoff_andEightFailuresEndFailedAndAreKept() {
        enqueue(NotificationKind.PAYMENT_FAILED, "payment-failed:2", Map.of());
        failSends = true;
        BillingOutboxDrainer d = drainer();
        d.drain(10);
        assertThat(string("SELECT status || '/' || attempts FROM master.billing_outbox")).isEqualTo("PENDING/1");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE next_attempt_at > now()")).isEqualTo(1);
        assertThat(d.drain(10)).as("backoff: not due").isZero();
        for (int i = 0; i < 8; i++) {
            exec("UPDATE master.billing_outbox SET next_attempt_at = now() WHERE status = 'PENDING'");
            d.drain(10);
        }
        assertThat(string("SELECT status FROM master.billing_outbox")).isEqualTo("FAILED");
        exec("UPDATE master.billing_outbox SET sent_at = now() - interval '30 days'");
        d.drain(10);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox")).as("FAILED rows are kept").isEqualTo(1);
        failSends = false;
        exec("UPDATE master.billing_outbox SET status = 'PENDING', attempts = 0, next_attempt_at = now()");
        assertThat(d.drain(10)).isEqualTo(1);
    }

    @Test
    void doneRowsArePurgedAfterFourteenDays() {
        enqueue(NotificationKind.ACCESS_RESTORED, "access-restored:1", Map.of());
        BillingOutboxDrainer d = drainer();
        d.drain(10);
        d.drain(10);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox")).isEqualTo(1);
        exec("UPDATE master.billing_outbox SET sent_at = now() - interval '15 days'");
        d.drain(10);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox")).isZero();
    }

    @Test
    void theSettingEmailEnabledFalse_suppressesTheMail_butCompletesTheRow() throws Exception {
        var s = settingsBody();
        ((com.fasterxml.jackson.databind.node.ObjectNode) s.get("emailEnabled")).put("PAYMENT_SUCCEEDED", false);
        assertThat(putSettings(s).getStatus()).isEqualTo(200);
        enqueue(NotificationKind.PAYMENT_SUCCEEDED, "payment-succeeded:3", Map.of());
        assertThat(drainer().drain(10)).isZero();
        assertThat(sent).isEmpty();
        assertThat(string("SELECT status FROM master.billing_outbox")).isEqualTo("DONE");
    }

    @Test
    void aMemberControlledShopName_cannotInjectAHeader_andIsEscapedInTheBody() {
        String evil = "Evil\r\nBcc: attacker@example.test <script>alert(1)</script>";
        enqueue(NotificationKind.PAYMENT_FAILED, "payment-failed:4", Map.of("shopName", evil));
        drainer().drain(10);
        MailMessage m = sent.get(0);
        assertThat(m.subject()).doesNotContain("\r").doesNotContain("\n").doesNotContain(" ");
        assertThat(m.html()).doesNotContain("<script>").contains("&lt;script&gt;");
    }

    @Test
    void aTenantThatIsGone_completesTheRowWithoutSending() {
        enqueue(NotificationKind.PAYMENT_FAILED, "payment-failed:5", Map.of());
        exec("UPDATE master.billing_outbox SET tenant_id = 999999999");
        assertThat(drainer().drain(10)).isZero();
        assertThat(string("SELECT status FROM master.billing_outbox")).isEqualTo("DONE");
    }
}
