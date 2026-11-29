package com.example.perfume_budget.platform.billing;

/** Published inside the transaction of every write to the billing settings or credentials (cache invalidation after commit). */
public record BillingConfigChanged() {
}
