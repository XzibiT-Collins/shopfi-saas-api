package com.example.perfume_budget.platform.billing.settings;

/**
 * The number each document type would issue NEXT in a year (billing.md 4.1 {@code numberPreviews}). BILL-05 (invoices)
 * issues through {@code BillingDocumentNumbers} (BILL-01b), which reads the real counters; an empty counter answers 1, the next number of a platform
 * that has issued nothing.
 */
public interface NextNumberSource {

    enum DocumentType { INVOICE, RECEIPT, CREDIT_NOTE }

    long next(DocumentType type, int year);
}
