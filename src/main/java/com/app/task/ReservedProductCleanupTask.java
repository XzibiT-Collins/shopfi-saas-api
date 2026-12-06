package com.app.task;

import com.app.entitlement.NotPlanGated;
import com.app.service.ReservedProductCleanupService;
import com.app.tenancy.TenantContext;
import com.app.tenancy.TenantRunner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;

@Slf4j
@Component
@RequiredArgsConstructor
public class ReservedProductCleanupTask {
    private final ReservedProductCleanupService reservedProductCleanupService;
    private final TenantRunner tenantRunner;
    private final Clock systemClock;

    @Value("${inventory.reservation.expiry-hours:1}")
    private long expiryHours;

    @NotPlanGated(reason = "releases expired stock reservations of orders that already exist; core inventory, never plan-gated")
    @Scheduled(fixedDelayString = "${inventory.reservation.cleanup-interval-ms:900000}")
    public void cleanupExpiredReservations() {
        log.info("Running reserved product cleanup task across active tenants");
        LocalDateTime cutoff = LocalDateTime.now(systemClock).minusHours(expiryHours);
        tenantRunner.forEachActiveTenant(() -> {
            int cleanedOrders = reservedProductCleanupService.cleanupExpiredReservations(cutoff);
            if (cleanedOrders > 0) {
                log.info("Reserved product cleanup released {} expired order(s) for tenant {}",
                        cleanedOrders, TenantContext.getSlug());
            }
        });
    }
}
