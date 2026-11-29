package com.example.perfume_budget.platform.billing.events;

/** Published in the transaction that records a VERIFIED successful charge (BILL-05 documents, BILL-02+ mail). */
public record PaymentSucceeded(long paymentId, long tenantId, String reference, String purpose, long amountPesewas) {
}
