package com.example.perfume_budget.platform.billing.job;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.card.Money;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Trial reminders (billing.md 16.2): {@code TRIAL_REMINDER} N days before the trial ends ({@code trialReminderDaysBefore},
 * a setting) and {@code TRIAL_ENDS_TODAY} at 00:00 UTC of the day it ends. Each is one {@code billing_outbox} row, unique by its
 * dedupe key (tenant, trial end, N), so a restart, a second instance or a settings edit never sends one twice; a setting edit
 * changes only reminders not yet created. An instant that was already past when the subscription began is never sent late; a
 * charge reminder is not sent for a cancelled or complimentary subscription; an edited trial end (a different epoch in the key)
 * cancels the still-unsent rows of the old end and schedules the new ones. The in-app side is the banner data of the summary.
 */
@Service
@NotPlanGated(reason = "platform-scope billing job: master tables only, never a tenant schema or a gated service")
public class TrialReminders {

    private final JdbcTemplate jdbc;
    private final BillingOutboxService outbox;
    private final AuthorizationStore authorizations;
    private final TransactionTemplate tx;

    public TrialReminders(JdbcTemplate jdbc, BillingOutboxService outbox, AuthorizationStore authorizations, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.authorizations = authorizations;
        this.tx = new TransactionTemplate(txManager);
    }

    private record Row(long tenantId, Instant trialEndsAt, String mode, boolean cancel, Long price, Instant createdAt, String shop,
                       String plan, String environment) {
    }

    /** @return how many reminder rows were created in this round */
    public int schedule(Instant now, BillingEnvironment activeEnvironment, BillingSettingsData cfg, int limit) {
        List<Row> rows = jdbc.query("SELECT s.tenant_id, s.trial_ends_at, s.billing_mode, s.cancel_at_period_end, s.locked_price_pesewas, "
                        + "s.created_at, t.display_name, p.name, s.environment FROM master.tenant_subscriptions s "
                        + "JOIN master.tenants t ON t.id = s.tenant_id JOIN master.plans p ON p.id = s.plan_id "
                        + "WHERE s.lifecycle_status = 'TRIALING' AND NOT s.complimentary AND s.trial_ends_at > ? "
                        + "AND (s.billing_mode = 'MANUAL' OR s.environment = ?) ORDER BY s.trial_ends_at LIMIT ?",
                (rs, i) -> {
                    long price = rs.getLong(5);
                    return new Row(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getString(3), rs.getBoolean(4), rs.wasNull() ? null : price,
                            rs.getTimestamp(6).toInstant(), rs.getString(7), rs.getString(8), rs.getString(9));
                }, Timestamp.from(now), activeEnvironment.name(), limit);
        int created = 0;
        for (Row r : rows) {
            Integer n = tx.execute(s -> one(r, now, cfg));
            created += n == null ? 0 : n;
        }
        return created;
    }

    private int one(Row r, Instant now, BillingSettingsData cfg) {
        long epoch = r.trialEndsAt().getEpochSecond();
        // an edited trial end: the unsent rows of the old end are cancelled (never deleted once sent)
        jdbc.update("DELETE FROM master.billing_outbox WHERE tenant_id = ? AND status = 'PENDING' AND kind IN ('TRIAL_REMINDER', 'TRIAL_ENDS_TODAY') "
                + "AND split_part(dedupe_key, ':', 3) <> ?", r.tenantId(), Long.toString(epoch));
        if (r.cancel()) {
            return 0;
        }
        int created = 0;
        Map<String, String> vars = variables(r, now);
        for (int days : cfg.trialReminderDaysBefore()) {
            Instant at = r.trialEndsAt().minus(Duration.ofDays(days));
            if (due(at, now, r)) {
                created += outbox.enqueue(NotificationKind.TRIAL_REMINDER, "trial-reminder:" + r.tenantId() + ":" + epoch + ":" + days,
                        r.tenantId(), vars) ? 1 : 0;
            }
        }
        Instant today = r.trialEndsAt().atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
        if (due(today, now, r)) {
            created += outbox.enqueue(NotificationKind.TRIAL_ENDS_TODAY, "trial-ends-today:" + r.tenantId() + ":" + epoch, r.tenantId(), vars) ? 1 : 0;
        }
        return created;
    }

    /** The instant has come, the trial has not ended, and the instant was not already past when the subscription began. */
    private static boolean due(Instant at, Instant now, Row r) {
        return !now.isBefore(at) && now.isBefore(r.trialEndsAt()) && at.isAfter(r.createdAt().truncatedTo(ChronoUnit.SECONDS));
    }

    private Map<String, String> variables(Row r, Instant now) {
        Map<String, String> v = new LinkedHashMap<>();
        v.put("shopName", r.shop());
        v.put("planName", r.plan());
        v.put("trialEndsAt", r.trialEndsAt().toString());
        v.put("daysLeft", Long.toString(Math.max(0, Duration.between(now, r.trialEndsAt()).getSeconds() / 86400)));
        if (r.price() != null) {
            v.put("amount", Money.decimal(r.price()));
        }
        if (r.mode().equals("PAYSTACK") && r.environment() != null) {
            authorizations.defaultCard(r.tenantId(), BillingEnvironment.valueOf(r.environment())).ifPresent(c -> v.put("cardLast4", c.last4()));
        }
        return v;
    }
}
