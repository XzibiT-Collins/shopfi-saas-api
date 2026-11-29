package com.example.perfume_budget.platform.billing.outbox;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.tenancy.TenantContext;
import io.micrometer.core.instrument.Gauge;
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

/** The billing outbox drain thread (precedent {@code OutboxDrainScheduler}): own {@link SmartLifecycle}, a failing round survives. */
@Component
@NotPlanGated(reason = "platform-scope billing outbox thread: master tables and MailTransport only, never a gated service")
public class BillingOutboxScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(BillingOutboxScheduler.class);

    private final BillingOutboxDrainer drainer;
    private final long intervalMs;
    private final boolean enabled;
    private final AtomicInteger threads = new AtomicInteger();
    private volatile ScheduledExecutorService executor;

    public BillingOutboxScheduler(BillingOutboxDrainer drainer, MeterRegistry meters,
                                  @Value("${billing.outbox.drain-interval-ms:5000}") long intervalMs,
                                  @Value("${billing.outbox.drain-enabled:true}") boolean enabled) {
        this.drainer = drainer;
        this.intervalMs = Math.max(100, intervalMs);
        this.enabled = enabled;
        Gauge.builder("shopfi.billing.outbox.depth", drainer, d -> {
            try {
                return d.depth();
            } catch (RuntimeException e) {
                return -1;
            }
        }).register(meters);
    }

    @Override
    public synchronized void start() {
        if (executor != null || !enabled) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "billing-outbox-drain-" + threads.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::round, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    public int round() {
        TenantContext.clear();
        try {
            return drainer.drain(50);
        } catch (RuntimeException | Error e) {
            log.error("Billing outbox drain round failed ({}); the next round runs as scheduled", e.getClass().getSimpleName());
            return 0;
        } finally {
            TenantContext.clear();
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
