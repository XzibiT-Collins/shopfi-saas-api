package com.example.perfume_budget.platform.billing.job;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingRound;
import com.example.perfume_budget.platform.billing.card.CardSetupRepository;
import com.example.perfume_budget.platform.billing.card.CardStepLimits;
import com.example.perfume_budget.platform.billing.card.CardVerifyRefunds;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.service.AdvisoryLocks;
import com.example.perfume_budget.tenancy.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The billing round (billing.md 15): PLATFORM scope, never inside a tenant context, never calling a gated service. A
 * session-level two-key advisory lock ({@link AdvisoryLocks#LEADER_ELECTION}) is held for the whole round so a second instance
 * does nothing; per subscription, {@code FOR UPDATE SKIP LOCKED} is the real mutual exclusion (the lock is only the leader
 * rule). A failing subscription never stops the round. Order: trial-end charges and trial endings (first, they are the money),
 * reminders, authorization cleanup, verification refunds still owed, housekeeping.
 * Without {@code billingEnabled} nothing is charged, ended, or reminded: existing tenants are untouched (O4); the housekeeping
 * and the deactivation of stored cards still run.
 */
@Component
@NotPlanGated(reason = "platform-scope billing round: master tables and Paystack only, never a tenant schema or a gated service")
public class DefaultBillingRound implements BillingRound {

    private static final Logger log = LoggerFactory.getLogger(DefaultBillingRound.class);
    static final int BATCH = 50;

    private final DataSource dataSource;
    private final BillingSettingsService settings;
    private final TrialEndService trialEnd;
    private final TrialReminders reminders;
    private final CardExpiryReminders cardExpiry;
    private final AuthorizationCleanup cleanup;
    private final CardVerifyRefunds refunds;
    private final CardSetupRepository setups;
    private final CardStepLimits limits;
    private final BillingClock clock;
    private final MeterRegistry meters;

    public DefaultBillingRound(DataSource dataSource, BillingSettingsService settings, TrialEndService trialEnd, TrialReminders reminders, CardExpiryReminders cardExpiry,
                               AuthorizationCleanup cleanup, CardVerifyRefunds refunds, CardSetupRepository setups, CardStepLimits limits,
                               BillingClock clock, MeterRegistry meters) {
        this.dataSource = dataSource;
        this.settings = settings;
        this.trialEnd = trialEnd;
        this.reminders = reminders;
        this.cardExpiry = cardExpiry;
        this.cleanup = cleanup;
        this.refunds = refunds;
        this.setups = setups;
        this.limits = limits;
        this.clock = clock;
        this.meters = meters;
    }

    @Override
    public Result runOnce(Instant now) {
        TenantContext.clear();
        try (Connection leader = dataSource.getConnection()) {
            if (!tryLock(leader)) {
                return new Result(now, 0, 0, 0, 0, 0, 0);
            }
            try {
                return doRound(now);
            } finally {
                unlock(leader);
            }
        } catch (SQLException | RuntimeException e) {
            meters.counter("shopfi.billing.job.failures", "job", "billing-round").increment();
            log.error("Billing round failed ({}); the next round runs as scheduled", e.getClass().getSimpleName());
            return new Result(now, 0, 0, 0, 0, 0, 0);
        } finally {
            TenantContext.clear();
        }
    }

    private Result doRound(Instant now) {
        BillingSettingsData cfg = settings.current();
        int charges = 0;
        int reminderRows = 0;
        if (cfg.billingEnabled()) {
            List<Long> due = trialEnd.due(now, cfg.activeEnvironment(), BATCH);
            for (Long id : due) {
                try {
                    TrialEndService.Result r = trialEnd.process(id, now, cfg);
                    if (r == TrialEndService.Result.CHARGED || r == TrialEndService.Result.FAILED) {
                        charges++;
                    }
                } catch (RuntimeException e) {
                    meters.counter("shopfi.billing.job.failures", "job", "trial-end").increment();
                    log.error("Trial end of subscription {} failed ({})", id, e.getClass().getSimpleName());
                }
            }
            if (!due.isEmpty()) {
                meters.summary("shopfi.billing.job.lag", "job", "trial-end").record(due.size());
            }
            try {
                reminderRows = reminders.schedule(now, cfg.activeEnvironment(), cfg, BATCH * 4);
            } catch (RuntimeException e) {
                meters.counter("shopfi.billing.job.failures", "job", "reminders").increment();
                log.error("Reminder scheduling failed ({})", e.getClass().getSimpleName());
            }
        }
        if (cfg.billingEnabled()) {
            step("card-expiry", () -> cardExpiry.schedule(now, cfg.activeEnvironment(), BATCH));
        }
        step("authorization-cleanup", () -> cleanup.run(now, cfg, BATCH));
        step("card-refunds", () -> refunds.retryOwed(BATCH));
        step("housekeeping", () -> {
            limits.purgeOldEvents();
            setups.expireSuccessTokens(now.minus(Duration.ofMinutes(16)));
            return setups.deleteOrphansAndOld(now.minus(Duration.ofDays(7)));
        });
        return new Result(now, charges, 0, 0, 0, reminderRows, 0);
    }

    private void step(String name, java.util.function.IntSupplier work) {
        try {
            work.getAsInt();
        } catch (RuntimeException e) {
            meters.counter("shopfi.billing.job.failures", "job", name).increment();
            log.error("Billing step {} failed ({})", name, e.getClass().getSimpleName());
        }
    }

    private static boolean tryLock(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_try_advisory_lock(?, hashtext(?))")) {
            ps.setInt(1, AdvisoryLocks.LEADER_ELECTION);
            ps.setString(2, "billing-round");
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void unlock(Connection c) {
        try (PreparedStatement ps = c.prepareStatement("SELECT pg_advisory_unlock(?, hashtext(?))")) {
            ps.setInt(1, AdvisoryLocks.LEADER_ELECTION);
            ps.setString(2, "billing-round");
            ps.execute();
        } catch (SQLException e) {
            log.warn("Could not release the billing round lock ({}); it ends with the connection", e.getClass().getSimpleName());
        }
    }

    /** The clock the scheduler hands each round. */
    public Instant now() {
        return clock.now();
    }
}
