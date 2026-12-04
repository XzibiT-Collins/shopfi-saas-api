package com.example.perfume_budget.platform.repository;

import com.example.perfume_budget.platform.enums.TenantStatus;
import com.example.perfume_budget.platform.model.Tenant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface TenantRepository extends JpaRepository<Tenant, Long>,
        org.springframework.data.jpa.repository.JpaSpecificationExecutor<Tenant> {

    Optional<Tenant> findBySlug(String slug);

    /**
     * Row lock on the tenant (SELECT ... FOR UPDATE), API-04 rework: webhook-token rotation and first-time minting
     * serialise on it, so two concurrent rotations cannot both answer with a URL (the loser's would already be dead).
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Tenant t where t.slug = :slug")
    Optional<Tenant> lockBySlug(@Param("slug") String slug);

    /**
     * DOMAIN-02: THE lookup that honours custom domains. Only a VERIFIED domain matches; PENDING/FAILED claims never
     * resolve a tenant. {@code host} must already be lower case (it hits the {@code lower(custom_domain)} unique index).
     */
    @Query("select t from Tenant t where lower(t.customDomain) = :host "
            + "and t.customDomainStatus = com.example.perfume_budget.platform.enums.CustomDomainStatus.VERIFIED")
    Optional<Tenant> findByVerifiedCustomDomain(@Param("host") String host);

    /** DOMAIN-02 write path only (conflict check before a claim): the owner of a domain in ANY status. */
    @Query("select t from Tenant t where lower(t.customDomain) = :host")
    Optional<Tenant> findCustomDomainClaim(@Param("host") String host);

    /**
     * DOMAIN-02 anti-squatting: clears another tenant's PENDING/FAILED claim whose age, counted from the LATER of the
     * claim time and the last time it was VERIFIED, exceeds the cutoff (so a domain that was VERIFIED until a moment
     * ago is not stale, rework F1). A VERIFIED domain never matches. Returns 1 when released.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Tenant t set t.customDomain = null, t.customDomainStatus = null, t.customDomainToken = null, "
            + "t.customDomainRequestedAt = null, t.customDomainCheckedAt = null, t.customDomainVerifiedAt = null, "
            + "t.customDomainLastVerifiedAt = null, t.customDomainFailure = null, "
            + "t.customDomainReverifyDueAt = null, t.customDomainMissCount = 0, t.customDomainMissingSince = null, t.updatedAt = CURRENT_TIMESTAMP "
            + "where t.id = :id and lower(t.customDomain) = :host "
            + "and t.customDomainStatus <> com.example.perfume_budget.platform.enums.CustomDomainStatus.VERIFIED "
            + "and t.customDomainRequestedAt < :cutoff "
            + "and (t.customDomainLastVerifiedAt is null or t.customDomainLastVerifiedAt < :cutoff)")
    int releaseStaleClaim(@Param("id") Long id, @Param("host") String host, @Param("cutoff") java.time.Instant cutoff);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Tenant t where t.id = :id")
    Optional<Tenant> lockById(@Param("id") Long id);

    Optional<Tenant> findBySchemaName(String schemaName);

    Optional<Tenant> findByWebhookToken(String webhookToken);

    boolean existsBySlug(String slug);

    boolean existsByOwnerEmail(String ownerEmail);

    List<Tenant> findByStatus(TenantStatus status);

    /** Registry page (PLAT-02). Reads {@code master.tenants} only, never a tenant schema. */
    org.springframework.data.domain.Page<Tenant> findByStatus(TenantStatus status,
                                                            org.springframework.data.domain.Pageable pageable);

    /**
     * PLAT-02: a PROVISIONING row whose saga died (crash/kill) is moved to FAILED so it can be reprovisioned; only
     * rows untouched since {@code cutoff} qualify, and the compare-and-set lets exactly one caller win.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Tenant t set t.status = com.example.perfume_budget.platform.enums.TenantStatus.FAILED, "
            + "t.updatedAt = CURRENT_TIMESTAMP where t.id = :id "
            + "and t.status = com.example.perfume_budget.platform.enums.TenantStatus.PROVISIONING "
            + "and t.updatedAt < :cutoff")
    int reclaimStuckProvisioning(@Param("id") Long id, @Param("cutoff") java.time.LocalDateTime cutoff);

    /**
     * Atomic compare-and-set used by provisioning to claim a PENDING/FAILED row; returns the number of
     * rows moved (0 = someone else owns it, so concurrent retries cannot both proceed).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Tenant t set t.status = :to, t.updatedAt = CURRENT_TIMESTAMP "
            + "where t.id = :id and t.status in :from")
    int transitionStatus(@Param("id") Long id, @Param("from") java.util.Collection<TenantStatus> from,
                         @Param("to") TenantStatus to);



    /** PLAN-01: tenants per plan and subscription status, for {@code tenantCounts} of the platform plan list. */
    @Query("select t.planId, t.subscriptionStatus, count(t) from Tenant t group by t.planId, t.subscriptionStatus")
    List<Object[]> countByPlanAndSubscriptionStatus();

    /**
     * Stale PENDING registrations are purged so an abandoned signup cannot hold a slug/email for long (SIGNUP-RESUME-01 AC4):
     * a NEVER verified one (no {@code verified_at} and no card-step row, which only a verified code creates) after
     * {@code unverifiedCutoff}, any other PENDING one after {@code cutoff}. {@code keepId} is never purged (-1: none).
     * The signup row goes with it (FK ON DELETE CASCADE); a card-step row is removed by the card-setup cleanup.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(nativeQuery = true, value = "DELETE FROM master.tenants t WHERE t.status = 'PENDING' AND t.id <> :keepId "
            + "AND (t.slug = :slug OR t.owner_email = :email) AND (t.created_at < :cutoff OR (t.created_at < :unverifiedCutoff "
            + "AND NOT EXISTS (SELECT 1 FROM master.tenant_signups s WHERE s.tenant_id = t.id AND s.verified_at IS NOT NULL) "
            + "AND NOT EXISTS (SELECT 1 FROM master.billing_card_setups c WHERE c.tenant_id = t.id)))")
    int deleteStalePending(@Param("slug") String slug, @Param("email") String email,
                           @Param("unverifiedCutoff") java.time.LocalDateTime unverifiedCutoff,
                           @Param("cutoff") java.time.LocalDateTime cutoff, @Param("keepId") long keepId);

    /** SIGNUP-RESUME-01: the id of the tenant owned by this (normalised) e-mail; a scalar, so nothing enters the persistence context. */
    @Query("select t.id from Tenant t where t.ownerEmail = :email")
    Optional<Long> findIdByOwnerEmail(@Param("email") String email);

    /** SIGNUP-RESUME-01 abandon: deletes the tenant only while it is still PENDING (a provisioning claim in between wins). */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("delete from Tenant t where t.id = :id and t.status = com.example.perfume_budget.platform.enums.TenantStatus.PENDING")
    int deletePendingById(@Param("id") Long id);

    /** PLAN-02: the subscription columns of one tenant (id, plan id, status, trial end), as a projection (no entity). */
    @Query("select t.id, t.planId, t.subscriptionStatus, t.trialEndsAt from Tenant t where t.id = :id")
    List<Object[]> findSubscriptionState(@Param("id") Long id);

    /** PLAN-02: the immutable id of the tenant with this slug (fallback when the request identity carries no id). */
    @Query("select t.id from Tenant t where t.slug = :slug")
    Optional<Long> findIdBySlug(@Param("slug") String slug);
}
