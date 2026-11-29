package com.example.perfume_budget.platform.billing.events;

/** Published when a refund is COMPLETED (the negative adjustment row is inserted once); BILL-05 issues the credit note. */
public record PaymentRefunded(long refundId, long adjustmentId, long paymentId, long tenantId, String refundKey, long amountPesewas) {
}
