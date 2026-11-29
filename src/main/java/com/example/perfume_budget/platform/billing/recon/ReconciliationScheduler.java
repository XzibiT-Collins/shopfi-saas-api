package com.example.perfume_budget.platform.billing.recon;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.paystack.CredentialAccess;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.service.AdvisoryLocks;
import com.example.perfume_budget.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reconciliation scheduler (billing.md 13, 15): its own thread on a {@link SmartLifecycle}, PLATFORM scope (never iterates a
 * tenant schema, clears the tenant context in {@code finally}), survives a failing round. The leader decision ("is a run due,
 * and register it") happens in one transaction under a two-key advisory lock ({@link AdvisoryLocks#LEADER_ELECTION}), and the
 * partial unique index on RUNNING runs backs it across instances. An incremental run every {@code reconcileIntervalMinutes},
 * a full scan nightly (24 h after the previous full scan).
 */
@Component
@NotPlanGated(reason = "platform-scope reconciliation scheduler: master billing tables only, never a tenant or a gated service")
public class ReconciliationScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationScheduler.class);
    static final String THREAD_PREFIX = "billing-reconcile-";

    private final ReconciliationService service;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    private final BillingSettingsService settings;
    private final CredentialAccess credentials;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final long tickMs;
    private final boolean enabled;
    private final AtomicInteger threads = new AtomicInteger();
    private volatile ScheduledExecutorService executor;

    public ReconciliationScheduler(ReconciliationService service, BillingSettingsService settings, CredentialAccess credentials,
                                   JdbcTemplate jdbc, PlatformTransactionManager txManager, io.micrometer.core.instrument.MeterRegistry meters,
                                   @Value("${billing.reconcile.tick-ms:60000}") long tickMs,
                                   @Value("${billing.reconcile.scheduler-enabled:true}") boolean enabled) {
        this.service = service;
        this.meters = meters;
        this.settings = settings;
        this.credentials = credentials;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.tickMs = Math.max(100, tickMs);
        this.enabled = enabled;
    }

    @Override
    public synchronized void start() {
        if (executor != null || !enabled) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, THREAD_PREFIX + threads.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::round, tickMs, tickMs, TimeUnit.MILLISECONDS);
    }

    /** One scheduling round for every environment with stored keys; public for tests. Returns the runs executed. */
    public int round() {
        TenantContext.clear();
        int executed = 0;
        try {
            BillingSettingsData cfg = settings.current();
            for (BillingEnvironment env : BillingEnvironment.values()) {
                if (credentials.secretKey(env).isEmpty()) {
                    continue;
                }
                try {
                    Optional<ReconciliationService.Run> run = decide(env, cfg);
                    if (run.isPresent()) {
                        service.execute(run.get());
                        executed++;
                    }
                } catch (RuntimeException e) {
                    meters.counter("shopfi.billing.job.failures", "job", "reconcile").increment();
                    log.error("Reconciliation scheduling failed for {} ({})", env, e.getClass().getSimpleName());
                }
            }
        } catch (RuntimeException | Error e) {
            meters.counter("shopfi.billing.job.failures", "job", "reconcile").increment();
            log.error("Reconciliation round failed ({}); the next round runs as scheduled", e.getClass().getSimpleName());
        } finally {
            TenantContext.clear();
        }
        return executed;
    }

    private Optional<ReconciliationService.Run> decide(BillingEnvironment env, BillingSettingsData cfg) {
        return tx.execute(s -> {
            Boolean leader = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(" + AdvisoryLocks.LEADER_ELECTION + ", hashtext(?))",
                    Boolean.class, "billing-reconcile:" + env.name());
            if (!Boolean.TRUE.equals(leader)) {
                return Optional.<ReconciliationService.Run>empty();
            }
            boolean fullDue = Boolean.TRUE.equals(jdbc.queryForObject("SELECT NOT EXISTS (SELECT 1 FROM master.billing_reconciliation_runs "
                    + "WHERE environment = ? AND kind = 'FULL' AND trigger = 'SCHEDULE' AND started_at > now() - interval '24 hours')",
                    Boolean.class, env.name()));
            boolean incrementalDue = Boolean.TRUE.equals(jdbc.queryForObject("SELECT NOT EXISTS (SELECT 1 FROM master.billing_reconciliation_runs "
                    + "WHERE environment = ? AND trigger = 'SCHEDULE' AND started_at > now() - make_interval(mins => ?))",
                    Boolean.class, env.name(), cfg.reconcileIntervalMinutes()));
            if (!fullDue && !incrementalDue) {
                return Optional.<ReconciliationService.Run>empty();
            }
            try {
                return Optional.of(service.start(env, fullDue, "SCHEDULE"));
            } catch (ReconciliationService.InProgress e) {
                return Optional.<ReconciliationService.Run>empty();
            }
        });
    }

    @Override
    public synchronized void stop() {
        ScheduledExecutorService e = executor;
        executor = null;
        if (e != null) {
            e.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }

}
