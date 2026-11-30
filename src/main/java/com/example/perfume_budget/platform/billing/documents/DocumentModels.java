package com.example.perfume_budget.platform.billing.documents;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The API shapes of the documents and the billing history (schemas {@code BillingDocument}, {@code PaymentView}, billing.md 9.7, 10). */
public final class DocumentModels {

    private DocumentModels() {
    }

    public enum Type {
        INVOICE, RECEIPT, CREDIT_NOTE;

        public static Type parse(String s) {
            try {
                return s == null ? null : valueOf(s);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    public record PlanView(String code, String name, String interval) {
    }

    @JsonPropertyOrder({"description", "quantity", "unitAmountPesewas", "amountPesewas"})
    public record LineItem(String description, int quantity, long unitAmountPesewas, long amountPesewas) {
    }

    @JsonPropertyOrder({"netPesewas", "taxPesewas", "totalPesewas", "taxRateBps", "taxInclusive", "taxLabel"})
    public record Amounts(long netPesewas, long taxPesewas, long totalPesewas, Integer taxRateBps, Boolean taxInclusive, String taxLabel) {
    }

    @JsonPropertyOrder({"id", "type", "number", "issuedAt", "currency", "reference", "paymentId", "adjustmentId", "relatedDocumentId",
            "status", "periodStart", "periodEnd", "plan", "lineItems", "amounts", "business", "member"})
    public record DocumentView(long id, String type, String number, Instant issuedAt, String currency, String reference, Long paymentId,
                               Long adjustmentId, Long relatedDocumentId, String status, Instant periodStart, Instant periodEnd,
                               PlanView plan, List<LineItem> lineItems, Amounts amounts, Map<String, String> business,
                               Map<String, Object> member) {
        /** Spring prints a returned body at TRACE; a document carries the member identity and the business identity, so it prints neither. */
        @Override
        public String toString() {
            return "DocumentView[id=" + id + ", type=" + type + "]";
        }
    }

    @JsonPropertyOrder({"id", "type", "number"})
    public record DocumentRef(long id, String type, String number) {
    }

    @JsonPropertyOrder({"id", "reference", "purpose", "status", "amountPesewas", "currency", "attemptNo", "planCode", "planName",
            "interval", "periodStart", "periodEnd", "createdAt", "paidAt", "failureCode", "refundedPesewas", "documents"})
    public record PaymentView(long id, String reference, String purpose, String status, long amountPesewas, String currency, int attemptNo,
                              String planCode, String planName, String interval, Instant periodStart, Instant periodEnd, Instant createdAt,
                              Instant paidAt, String failureCode, long refundedPesewas, List<DocumentRef> documents) {
    }

    public record Page<T>(List<T> items, int page, int size, long totalElements, int totalPages) {
    }

    /** The stored row as read (with the joined reference and the redaction flag); the redaction overlay is applied by the view mapper. */
    public record Row(long id, String type, String number, long tenantId, String tenantSlug, Long paymentId, Long adjustmentId,
                      Long relatedDocumentId, Instant issuedAt, Instant periodStart, Instant periodEnd, String planCode, String planName,
                      String planInterval, String lineItems, long net, long tax, long total, Integer taxRateBps, boolean taxInclusive,
                      String taxLabel, String business, String member, String reference, boolean redacted) {
        @Override
        public String toString() {
            return "Row[id=" + id + ", type=" + type + "]";
        }
    }
}
