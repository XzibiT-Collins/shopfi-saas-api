package com.example.perfume_budget.platform.billing.job;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Dunning reminders during the grace (billing.md 16.2): {@code GRACE_REMINDER} N days after the first failure
 * ({@code graceReminderOffsetsDays}) and {@code GRACE_ENDING} N days before the grace ends ({@code graceEndingReminderDaysBefore}), each
 * ONE outbox row unique by (tenant, grace start, N): a restart, a second instance or a settings edit never sends one twice, and an edit
 * only changes reminders not yet created. A reminder is only created while the grace is running and never for an instant before the
 * grace started. The in-app side is the banner of the summary.
 */
@Service
@NotPlanGated(reason = "platform-scope billing job: master tables only, never a tenant schema or a gated service")
public class GraceReminders {

    private record Row(long tenantId, Instant startedAt, Instant endsAt, long amount, Instant nextRetryAt) {
    }

    private final JdbcTemplate jdbc;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final TransactionTemplate tx;

    public GraceReminders(JdbcTemplate jdbc, BillingOutboxService outbox, NoticeVariables notices, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.notices = notices;
        this.tx = new TransactionTemplate(txManager);
    }

    /** @return how many reminder rows were created in this round */
    public int schedule(Instant now, BillingSettingsData cfg, int limit) {
        List<Row> rows = jdbc.query("SELECT s.tenant_id, s.grace_started_at, s.grace_ends_at, coalesce(s.locked_price_pesewas, 0), "
                        + "CASE WHEN s.payment_status = 'RETRYING' THEN s.next_billing_at END FROM master.tenant_subscriptions s "
                        + "WHERE s.lifecycle_status = 'PAST_DUE' AND s.access_state = 'GRACE' AND s.grace_started_at IS NOT NULL "
                        + "AND s.grace_ends_at IS NOT NULL AND s.grace_ends_at > ? ORDER BY s.grace_started_at LIMIT ?",
                (rs, i) -> new Row(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getTimestamp(3).toInstant(), rs.getLong(4),
                        rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()), Timestamp.from(now), limit);
        int created = 0;
        for (Row r : rows) {
            Integer n = tx.execute(s -> one(r, now, cfg));
            created += n == null ? 0 : n;
        }
        return created;
    }

    private int one(Row r, Instant now, BillingSettingsData cfg) {
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(r.tenantId()));
        vars.put("amount", NoticeVariables.amount(r.amount()));
        vars.put("graceEndsAt", r.endsAt().toString());
        if (r.nextRetryAt() != null) {
            vars.put("nextRetryAt", r.nextRetryAt().toString());
        }
        vars.put("billingUrl", "/admin/settings/billing");
        long epoch = r.startedAt().getEpochSecond();
        int created = 0;
        for (int days : cfg.graceReminderOffsetsDays()) {
            Instant at = r.startedAt().plus(Duration.ofDays(days));
            if (due(at, now, r)) {
                created += outbox.enqueue(NotificationKind.GRACE_REMINDER, "grace-reminder:" + r.tenantId() + ":" + epoch + ":" + days, r.tenantId(), vars) ? 1 : 0;
            }
        }
        for (int days : cfg.graceEndingReminderDaysBefore()) {
            Instant at = r.endsAt().minus(Duration.ofDays(days));
            if (due(at, now, r)) {
                created += outbox.enqueue(NotificationKind.GRACE_ENDING, "grace-ending:" + r.tenantId() + ":" + epoch + ":" + days, r.tenantId(), vars) ? 1 : 0;
            }
        }
        return created;
    }

    /** The instant has come, the grace is still running, and the instant is after the grace began. */
    private static boolean due(Instant at, Instant now, Row r) {
        return !now.isBefore(at) && now.isBefore(r.endsAt()) && at.isAfter(r.startedAt());
    }
}
