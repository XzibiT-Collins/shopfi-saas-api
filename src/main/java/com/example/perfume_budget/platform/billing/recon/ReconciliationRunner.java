package com.example.perfume_budget.platform.billing.recon;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.tenancy.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Executes a MANUAL reconciliation run off the request thread (the HTTP answer is 202 with the RUNNING run). */
@Component
@NotPlanGated(reason = "platform-scope manual reconciliation run: master billing tables only, never a tenant or a gated service")
public class ReconciliationRunner {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationRunner.class);
    private final AtomicInteger threads = new AtomicInteger();
    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "billing-reconcile-manual-" + threads.incrementAndGet());
        t.setDaemon(true);
        return t;
    });
    private final ReconciliationService service;

    public ReconciliationRunner(ReconciliationService service) {
        this.service = service;
    }

    public void submit(ReconciliationService.Run run) {
        pool.submit(() -> {
            TenantContext.clear();
            try {
                service.execute(run);
            } catch (RuntimeException e) {
                log.error("Manual reconciliation run {} failed ({})", run.id(), e.getClass().getSimpleName());
            } finally {
                TenantContext.clear();
            }
        });
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }
}
