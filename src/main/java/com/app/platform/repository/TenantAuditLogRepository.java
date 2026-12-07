package com.app.platform.repository;

import com.app.platform.model.TenantAuditLog;
import org.springframework.data.repository.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Deliberately NOT a JpaRepository: only insert and read exist, so no code path can update or delete audit rows.
 */
@org.springframework.stereotype.Repository
public interface TenantAuditLogRepository extends Repository<TenantAuditLog, Long> {

    TenantAuditLog saveAndFlush(TenantAuditLog entry);

    List<TenantAuditLog> findByTenantSlugOrderByIdAsc(String tenantSlug);

    long count();

    /**
     * Console read (PLAT-04): one tenant's rows, paged; the caller supplies a deterministic sort. Keyed on tenant_id
     * (idx_tenant_audit_log_tenant), so a reused slug never inherits the audit history of a purged tenant.
     */
    org.springframework.data.domain.Page<TenantAuditLog> findByTenantId(Long tenantId,
                                                                        org.springframework.data.domain.Pageable pageable);

    /** Newest row of a phase for a tenant (used to detect an INTENT that never got its OUTCOME). */
    Optional<TenantAuditLog> findFirstByTenantIdAndPhaseOrderByIdDesc(Long tenantId,
                                                                      com.app.platform.enums.TenantAuditPhase phase);

    /** True if an OUTCOME-style row of exactly this action and starting status exists after {@code id}. */
    boolean existsByTenantIdAndPhaseAndActionAndPreviousStatusAndIdGreaterThan(
            Long tenantId, com.app.platform.enums.TenantAuditPhase phase,
            com.app.platform.enums.TenantAction action,
            com.app.platform.enums.TenantStatus previousStatus, Long id);

    boolean existsByTenantIdAndPhaseAndIdGreaterThan(Long tenantId,
                                                     com.app.platform.enums.TenantAuditPhase phase, Long id);
}
