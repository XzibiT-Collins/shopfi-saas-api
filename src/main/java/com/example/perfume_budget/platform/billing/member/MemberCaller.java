package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.model.User;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.repository.TenantRepository;
import com.example.perfume_budget.tenancy.TenantContext;
import com.example.perfume_budget.tenancy.TenantIdentity;
import com.example.perfume_budget.tenancy.TenantScope;
import com.example.perfume_budget.utils.AuthUserUtil;
import org.springframework.stereotype.Component;

/**
 * Who is calling a member billing endpoint: the tenant is ALWAYS the request's resolved tenant ({@link TenantContext}), never a
 * parameter, and the actor is the signed-in tenant user (billing.md 9, S5). Billing rows are keyed by the immutable tenant id.
 */
@Component
public class MemberCaller {

    /** The resolved caller. {@code userId} / {@code email} are the ADMIN user of the request (audit actor). */
    public record Caller(long tenantId, String slug, Long userId, String email, BillingActor adminActor) {
        public Caller(long tenantId, String slug, Long userId, String email) {
            this(tenantId, slug, userId, email, null);
        }

        /** BILL-06: the platform console acting on a tenant's subscription: the audit actor is the real SUPER_ADMIN, never the tenant user. */
        public static Caller byAdmin(long tenantId, String slug, BillingActor admin) {
            return new Caller(tenantId, slug, null, null, admin);
        }

        public BillingActor actor() {
            return adminActor != null ? adminActor : BillingActor.member(userId, email);
        }
    }

    private final TenantRepository tenants;
    private final AuthUserUtil authUser;

    public MemberCaller(TenantRepository tenants, AuthUserUtil authUser) {
        this.tenants = tenants;
        this.authUser = authUser;
    }

    public Caller caller() {
        TenantIdentity identity = TenantContext.get();
        if (identity == null || identity.scope() != TenantScope.TENANT || identity.slug() == null) {
            throw new IllegalStateException("a member billing request needs a resolved tenant");
        }
        long tenantId = identity.tenantId() != null ? identity.tenantId() : tenants.findIdBySlug(identity.slug())
                .orElseThrow(() -> new IllegalStateException("no tenant row for the current tenant"));
        User user = authUser.getCurrentUser();
        return new Caller(tenantId, identity.slug(), user == null ? null : user.getId(), user == null ? null : user.getEmail());
    }
}
