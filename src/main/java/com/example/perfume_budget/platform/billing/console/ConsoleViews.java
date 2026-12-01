package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.member.MemberViews;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The platform console response shapes of docs/api/billing.schema.json (billing.md 11). Plain records; nulls are written. */
public final class ConsoleViews {

    private ConsoleViews() {
    }

    public record TenantRef(long id, String slug, String displayName, String ownerEmail) {
    }

    public record PlanCodeName(String code, String name) {
    }

    public record LastPayment(String status, Instant at, long amountPesewas) {
    }

    public record SubscriptionRow(TenantRef tenant, PlanCodeName plan, String interval, MemberViews.State state, String billingMode,
                                  String environment, Instant trialEndsAt, Instant currentPeriodEnd, Instant nextBillingAt,
                                  Long nextBillingAmountPesewas, boolean cardOnFile, LastPayment lastPayment, int version) {
    }

    public record SubscriptionPage(List<SubscriptionRow> items, int page, int size, long totalElements, int totalPages, String sort,
                                   String direction, Map<String, Long> facets) {
    }

    public record RetryAttempt(int attemptNo, Instant scheduledFor, String status) {
    }

    public record Grace(Instant startedAt, Instant endsAt, String reason, List<RetryAttempt> retrySchedule) {
    }

    public record ComplimentaryInfo(String planCode, Instant since, Instant until, String reason, String grantedBy) {
    }

    public record Transition(Instant at, String event, MemberViews.State from, MemberViews.State to, String actorType, String reference) {
    }

    public record LockedPrices(long MONTHLY, long ANNUAL) {
    }

    public record Adjustment(long id, String type, long amountPesewas, Long paymentId, String reason, String actorEmail, Instant createdAt) {
    }

    public record AdminPayment(long id, String reference, String purpose, String status, long amountPesewas, String currency, int attemptNo,
                               String environment, String planCode, String interval, Instant periodStart, Instant periodEnd, Instant createdAt,
                               Instant paidAt, Instant verifiedAt, Long feesPesewas, String failureCode, boolean flagged, String flagReason,
                               long refundedPesewas, long pendingRefundPesewas, long refundableRemainingPesewas, Instant refundableUntil,
                               List<MemberViews.DocRef> documents) {
    }

    public record SubscriptionDetail(TenantRef tenant, MemberViews.PlanRef plan, String interval, MemberViews.State state, String billingMode,
                                     String environment, boolean manualRestriction, List<String> allowedActions, Long releasablePaymentId,
                                     Instant trialEndsAt,
                                     MemberViews.Period currentPeriod, Instant anchorAt, Instant nextBillingAt, LockedPrices lockedPricesPesewas,
                                     Grace grace, MemberViews.PendingChange pendingChange, MemberViews.PriceChange priceChange,
                                     ComplimentaryInfo complimentary, MemberViews.Card card, int version, List<Transition> timeline,
                                     List<AdminPayment> payments, List<MemberViews.DocRef> documents, List<Adjustment> adjustments,
                                     List<Map<String, Object>> recentAudit) {
    }

    public record HistoryItem(Instant at, String kind, String summary, String reference, Long amountPesewas, Long id) {
    }

    public record HistoryPage(List<HistoryItem> items, int page, int size, long totalElements, int totalPages) {
    }

    public record Refund(long id, long paymentId, long amountPesewas, String status, String reason, String requestedBy, Instant requestedAt,
                         Instant completedAt, Long adjustmentId, Long creditNoteId, boolean cancelledSubscription) {
    }

    public record RefundResult(Refund refund, AdminPayment payment) {
    }

    /** What the answer of an idempotent POST is: a status and a body held as a JSON tree (stored and replayed verbatim). */
    public record Answer(int status, JsonNode body) {
    }
}
