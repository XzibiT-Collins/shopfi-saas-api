package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.state.BillingInterval;

/**
 * The plan a payment was made for (billing.md 9.7, BILL-03): plan id, code and name, the billing interval and the FINAL price
 * of that interval at the moment the payment row was inserted. Stored on the payment row (immutable), so the history and the
 * BILL-05 invoices never depend on the live catalog, and a late webhook applies exactly what was charged.
 */
public record PlanSnapshot(long planId, String code, String name, BillingInterval interval, long pricePesewas) {
}
