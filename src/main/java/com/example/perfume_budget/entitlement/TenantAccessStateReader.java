package com.example.perfume_budget.entitlement;

/**
 * PLAN-07a: the read-only view of the request tenant's billing access state (TenantContext only, through the generation-guarded
 * entitlement cache). Billing code (the store lock) depends on this and never on the plan enforcement itself, so it can never gate
 * a billing route by plan (PlanGateSourceScanTest).
 */
public interface TenantAccessStateReader {

    /** The access state of the request's tenant; FULL when the tenant has no billing projection. */
    AccessState currentAccessState();
}
