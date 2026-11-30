package com.example.perfume_budget.platform.billing.job;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingRound;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dedicated scheduler of the billing round (billing.md 15): its own daemon thread on a {@link SmartLifecycle} (precedent
 * {@code ReconciliationScheduler}), one round every {@code billingRunIntervalSeconds} (read from the settings each time, so an
 * edit applies at the next tick), the billing clock (never the global one), and a failing round never stops the schedule.
 */
@Component
@NotPlanGated(reason = "platform-scope billing scheduler: delegates to the billing round, never a tenant schema or a gated service")
public class BillingRoundScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(BillingRoundScheduler.class);
    static final String THREAD_PREFIX = "billing-round-";

    private final BillingRound round;
    private final BillingClock clock;
    private final BillingSettingsService settings;
    private final MeterRegistry meters;
    private final boolean enabled;
    private final long tickMs;
    private final AtomicInteger threads = new AtomicInteger();
    private volatile ScheduledExecutorService executor;
    private volatile long lastRunMillis;

    public BillingRoundScheduler(BillingRound round, BillingClock clock, BillingSettingsService settings, MeterRegistry meters,
                                 @Value("${billing.round.scheduler-enabled:true}") boolean enabled,
                                 @Value("${billing.round.tick-ms:5000}") long tickMs) {
        this.round = round;
        this.clock = clock;
        this.settings = settings;
        this.meters = meters;
        this.enabled = enabled;
        this.tickMs = Math.max(100, tickMs);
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
        executor.scheduleWithFixedDelay(this::tick, tickMs, tickMs, TimeUnit.MILLISECONDS);
    }

    /** One tick: runs a round when the configured interval has elapsed; public for tests. */
    public boolean tick() {
        try {
            long interval = Math.max(10, settings.current().billingRunIntervalSeconds()) * 1000L;
            long now = System.currentTimeMillis();
            if (now - lastRunMillis < interval) {
                return false;
            }
            lastRunMillis = now;
            round.runOnce(clock.now());
            return true;
        } catch (RuntimeException | Error e) {
            meters.counter("shopfi.billing.job.failures", "job", "billing-round-scheduler").increment();
            log.error("Billing round tick failed ({}); the next tick runs as scheduled", e.getClass().getSimpleName());
            return false;
        }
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
