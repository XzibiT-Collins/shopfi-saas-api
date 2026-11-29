package com.example.perfume_budget.platform.billing.webhook;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.tenancy.TenantContext;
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
 * The webhook event worker (billing.md 12.6, 15): its own thread on a {@link SmartLifecycle}, a bounded batch per round, a
 * failing round survives (the next one runs as scheduled), no tenant context in or out (cleared in {@code finally}).
 */
@Component
@NotPlanGated(reason = "platform-scope billing worker thread: master billing tables only, never a gated service")
public class WebhookEventWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WebhookEventWorker.class);
    static final String THREAD_PREFIX = "billing-webhook-worker-";

    private final WebhookEventProcessor processor;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    private final long intervalMs;
    private final int batchSize;
    private final boolean enabled;
    private final AtomicInteger threads = new AtomicInteger();
    private volatile ScheduledExecutorService executor;

    public WebhookEventWorker(WebhookEventProcessor processor, io.micrometer.core.instrument.MeterRegistry meters,
                              @Value("${billing.webhook.worker-interval-ms:1000}") long intervalMs,
                              @Value("${billing.webhook.worker-batch-size:20}") int batchSize,
                              @Value("${billing.webhook.worker-enabled:true}") boolean enabled) {
        this.processor = processor;
        this.meters = meters;
        this.intervalMs = Math.max(50, intervalMs);
        this.batchSize = Math.max(1, Math.min(batchSize, 100));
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
        executor.scheduleWithFixedDelay(this::round, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    /** One round; public for tests that drive the worker without waiting for the timer. */
    public int round() {
        TenantContext.clear();
        try {
            return processor.processBatch(batchSize);
        } catch (RuntimeException | Error e) {
            meters.counter("shopfi.billing.job.failures", "job", "webhook-worker").increment();
            log.error("Billing webhook worker round failed ({}); the next round runs as scheduled", e.getClass().getSimpleName());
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
