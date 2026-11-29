package com.example.perfume_budget.platform.billing.events;

/** Published in the transaction that records a VERIFIED failed charge. */
public record PaymentFailed(long paymentId, long tenantId, String reference, String purpose, String failureCode) {
}
