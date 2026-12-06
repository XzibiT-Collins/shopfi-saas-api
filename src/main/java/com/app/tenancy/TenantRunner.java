package com.app.tenancy;

import com.app.platform.enums.TenantStatus;
import com.app.platform.model.Tenant;
import com.app.platform.service.TenantRegistryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import com.app.utils.SafeStackTrace;

/**
 * Runs an action once per ACTIVE tenant with that tenant bound to {@link TenantContext}. Used by
 * scheduled jobs that would otherwise execute against a single (neutral) schema. A failure for
 * one tenant is logged and does not stop the others; context is always cleared afterwards.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TenantRunner {

    private final TenantRegistryService tenantRegistryService;

    public void forEachActiveTenant(Runnable action) {
        for (Tenant tenant : tenantRegistryService.findByStatus(TenantStatus.ACTIVE)) {
            try {
                TenantContext.set(TenantIdentity.tenant(tenant.getId(), tenant.getSlug(), tenant.getSchemaName(), tenant.getDisplayName()));
                action.run();
            } catch (Exception e) {
                log.error("Scheduled action failed for tenant {}: {}", tenant.getSlug(), SafeStackTrace.of(e));
                log.debug("Scheduled action failure detail for tenant {}", tenant.getSlug(), e);
            } finally {
                TenantContext.clear();
            }
        }
    }
}
