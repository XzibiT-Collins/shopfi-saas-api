package com.example.perfume_budget.platform.model;

import com.example.perfume_budget.platform.enums.CustomDomainStatus;
import com.example.perfume_budget.platform.enums.SubscriptionStatus;
import com.example.perfume_budget.platform.enums.TenantStatus;
import jakarta.persistence.*;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;
import lombok.*;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * Tenant registry row. Lives in the {@code master} schema (schema-qualified) so it
 * resolves regardless of the request's tenant search_path.
 *
 * <p>{@code slug} is the public identifier (host/JWT); {@code schemaName} is the
 * physical PostgreSQL schema — kept distinct on purpose.
 */
@Getter
@Setter
@Builder
@Entity
@Table(name = "tenants", schema = "master")
@AllArgsConstructor
@NoArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class Tenant {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Pattern(regexp = "^[a-z0-9-]{3,40}$")
    @Column(nullable = false, unique = true, length = 40)
    private String slug;

    @Column(name = "display_name", nullable = false)
    private String displayName;

    @Column(name = "schema_name", nullable = false, unique = true, length = 63)
    private String schemaName;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TenantStatus status;

    /**
     * PLAN-01: the tenant's plan ({@code master.plans.id}). PLAN-08h: sign-up takes the plan the member chose (validated
     * against the offered plans by the server) or the {@code is_default_for_signup} plan; the platform console changes it
     * ({@code PUT /platform/tenants/{slug}/plan}).
     */
    @Column(name = "plan_id", nullable = false)
    private Long planId;

    /**
     * PLAN-08h: the billing interval chosen at sign-up (MONTHLY when none was sent, and for every tenant created before V63). Read by
     * provisioning when it creates the subscription (card step amount, trial first charge, first payment, locked price).
     */
    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "signup_interval", nullable = false, length = 10)
    private com.example.perfume_budget.platform.billing.state.BillingInterval signupInterval =
            com.example.perfume_budget.platform.billing.state.BillingInterval.MONTHLY;

    /** PLAN-01: TRIALING from sign-up; ACTIVE / CANCELED from the console; PAST_DUE from PLAN-06 billing. */
    @Builder.Default
    @Enumerated(EnumType.STRING)
    @Column(name = "subscription_status", nullable = false, length = 20)
    private SubscriptionStatus subscriptionStatus = SubscriptionStatus.TRIALING;

    /**
     * PLAN-01: end of the trial; null until provisioning first completes, then set ONCE (only while null) to completion
     * time + the plan's trial days. Reactivate / reprovision / re-approve never reset it; only the console extends it.
     */
    @Column(name = "trial_ends_at")
    private Instant trialEndsAt;

    @Email
    @Column(name = "owner_email", nullable = false, unique = true)
    private String ownerEmail;

    /**
     * The tenant's own storefront host (DOMAIN-02), lower case, no trailing dot. Written only by
     * {@code CustomDomainService} after {@code CustomDomains} validation. Unique across tenants case-insensitively
     * (master index {@code uq_tenants_custom_domain_lower}). Honoured ONLY while {@link #customDomainStatus} is
     * VERIFIED: read it through {@link #verifiedCustomDomain()} or
     * {@code TenantRegistryService#findByVerifiedCustomDomain}.
     */
    @Column(name = "custom_domain")
    private String customDomain;

    @Enumerated(EnumType.STRING)
    @Column(name = "custom_domain_status", length = 20)
    private CustomDomainStatus customDomainStatus;

    /** Random value the tenant publishes in DNS (TXT) to prove control of {@link #customDomain}. Not a secret. */
    @Column(name = "custom_domain_token", length = 64)
    private String customDomainToken;

    @Column(name = "custom_domain_requested_at")
    private Instant customDomainRequestedAt;

    @Column(name = "custom_domain_checked_at")
    private Instant customDomainCheckedAt;

    @Column(name = "custom_domain_verified_at")
    private Instant customDomainVerifiedAt;

    /**
     * Last time this claim was SEEN VERIFIED: set on every successful verification and stamped with "now" when a
     * re-verification turns VERIFIED into FAILED; untouched by PENDING/FAILED to FAILED. Unlike
     * {@link #customDomainVerifiedAt} it survives the failure, so the anti-squatting release
     * ({@code unverified-claim-ttl-hours}) counts from it (DOMAIN-02 rework F1, F1b).
     */
    @Column(name = "custom_domain_last_verified_at")
    private Instant customDomainLastVerifiedAt;

    /** Machine-readable reason of the last failed check (e.g. {@code TXT_RECORD_NOT_FOUND}); null otherwise. */
    @Column(name = "custom_domain_failure", length = 40)
    private String customDomainFailure;

    /**
     * DOMAIN-03: next scheduled re-verification; also the row lease while an instance is checking it. Only set while
     * VERIFIED (database check constraint); null on a VERIFIED row means due now.
     */
    @Column(name = "custom_domain_reverify_due_at")
    private Instant customDomainReverifyDueAt;

    /** DOMAIN-03: consecutive definite "proof absent" answers of the scheduled job (0 unless VERIFIED and failing). */
    @Column(name = "custom_domain_miss_count", nullable = false)
    private int customDomainMissCount;

    /** DOMAIN-03: first miss of the current streak (start of the grace period); null when the streak is empty. */
    @Column(name = "custom_domain_missing_since")
    private Instant customDomainMissingSince;

    /** Opaque token embedded in this tenant's Paystack webhook URL (/api/v1/webhook/{token}). */
    @Column(name = "webhook_token", unique = true, length = 64)
    private String webhookToken;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /**
     * The custom domain only when it is VERIFIED; a PENDING or FAILED claim is never honoured (DOMAIN-02 AC2).
     */
    public Optional<String> verifiedCustomDomain() {
        if (customDomainStatus != CustomDomainStatus.VERIFIED || customDomain == null || customDomain.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(customDomain.strip().toLowerCase(java.util.Locale.ROOT));
    }

    /** Clears the custom domain and every verification field (removal, release). */
    public void clearCustomDomain() {
        customDomain = null;
        customDomainStatus = null;
        customDomainToken = null;
        customDomainRequestedAt = null;
        customDomainCheckedAt = null;
        customDomainVerifiedAt = null;
        customDomainLastVerifiedAt = null;
        customDomainFailure = null;
        clearReverifyState();
    }

    /** DOMAIN-03: drops the re-verification schedule and miss streak (every exit from VERIFIED, every new claim). */
    public void clearReverifyState() {
        customDomainReverifyDueAt = null;
        customDomainMissCount = 0;
        customDomainMissingSince = null;
    }
}
