package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.BillingEnvironment;

import java.time.Instant;

/** One row of {@code master.billing_payments} (a charge attempt). */
public record Payment(long id, long tenantId, String tenantSlug, String tenantOwnerEmail, BillingEnvironment environment,
                      String reference, String purpose, long amountPesewas, String status, int attemptNo, String customerEmail,
                      boolean flagged, Instant createdAt, Instant periodStart, Instant periodEnd) {

    public boolean inFlight() {
        return status.equals("INITIATED") || status.equals("PENDING");
    }

    /** Never prints the e-mail. */
    @Override
    public String toString() {
        return "Payment[id=" + id + ", reference=" + reference + ", status=" + status + "]";
    }
}
