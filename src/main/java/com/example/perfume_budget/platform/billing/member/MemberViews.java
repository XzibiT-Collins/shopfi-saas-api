package com.example.perfume_budget.platform.billing.member;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.time.Instant;
import java.util.List;

/**
 * The member billing response shapes of docs/api/billing.schema.json ({@code BillingSummary}, {@code BillingBannerView},
 * {@code ChangePreview}, {@code ChangeResult}, {@code CancelResult}, {@code PaymentView}, {@code Card}, ...). Plain immutable
 * records: no entity, no authorization, no secret can reach them. Nulls are written (the contract lists them), timestamps are
 * whole seconds in UTC.
 */
public final class MemberViews {

    private MemberViews() {
    }

    public record PlanRef(long id, String code, String name, long monthlyPricePesewas, long annualPricePesewas) {
    }

    public record Card(String brand, String last4, int expMonth, int expYear, String bank, boolean expiringSoon) {
    }

    public record Period(Instant start, Instant end) {
    }

    public record State(String lifecycleStatus, boolean cancelAtPeriodEnd, boolean complimentary, String paymentStatus, String accessState) {
    }

    public record NextBilling(Instant at, long amountPesewas, String planCode, String interval, String reason) {
    }

    public record Grace(Instant startedAt, Instant endsAt, Instant nextRetryAt, int retriesRemaining, String reason) {
    }

    public record PendingChange(String kind, long planId, String planCode, String planName, String interval, Instant effectiveAt,
                                long pricePesewas) {
    }

    public record PriceChange(long oldPricePesewas, long newPricePesewas, Instant notifiedAt, Instant earliestEffectiveAt, String interval) {
    }

    /** Only the keys a banner kind carries are set (the rest are null and omitted from the JSON). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonPropertyOrder({"trialEndsAt", "daysLeft", "cardOnFile", "graceEndsAt", "nextRetryAt", "amountPesewas", "expMonth", "expYear", "last4",
            "effectiveAt", "oldPricePesewas", "newPricePesewas", "documentId", "documentType", "endsAt"})
    public record BannerParams(Instant trialEndsAt, Integer daysLeft, Boolean cardOnFile, Instant graceEndsAt, Instant nextRetryAt,
                               Long amountPesewas, Integer expMonth, Integer expYear, String last4, Instant effectiveAt,
                               Long oldPricePesewas, Long newPricePesewas, Long documentId, String documentType, Instant endsAt) {
        public static Builder builder() {
            return new Builder();
        }

        /** Small builder so each banner kind states exactly its own params. */
        public static final class Builder {
            private Instant trialEndsAt;
            private Integer daysLeft;
            private Boolean cardOnFile;
            private Instant graceEndsAt;
            private Instant nextRetryAt;
            private Long amountPesewas;
            private Integer expMonth;
            private Integer expYear;
            private String last4;
            private Instant effectiveAt;
            private Long oldPricePesewas;
            private Long newPricePesewas;
            private Long documentId;
            private String documentType;
            private Instant endsAt;

            public Builder trialEndsAt(Instant v) {
                trialEndsAt = v;
                return this;
            }

            public Builder daysLeft(int v) {
                daysLeft = v;
                return this;
            }

            public Builder cardOnFile(boolean v) {
                cardOnFile = v;
                return this;
            }

            public Builder graceEndsAt(Instant v) {
                graceEndsAt = v;
                return this;
            }

            public Builder nextRetryAt(Instant v) {
                nextRetryAt = v;
                return this;
            }

            public Builder amount(long v) {
                amountPesewas = v;
                return this;
            }

            public Builder card(int month, int year, String last4) {
                expMonth = month;
                expYear = year;
                this.last4 = last4;
                return this;
            }

            public Builder effectiveAt(Instant v) {
                effectiveAt = v;
                return this;
            }

            public Builder prices(long oldPrice, long newPrice) {
                oldPricePesewas = oldPrice;
                newPricePesewas = newPrice;
                return this;
            }

            public Builder document(long id, String type) {
                documentId = id;
                documentType = type;
                return this;
            }

            public Builder endsAt(Instant v) {
                endsAt = v;
                return this;
            }

            public BannerParams build() {
                return new BannerParams(trialEndsAt, daysLeft, cardOnFile, graceEndsAt, nextRetryAt, amountPesewas, expMonth, expYear, last4,
                        effectiveAt, oldPricePesewas, newPricePesewas, documentId, documentType, endsAt);
            }
        }
    }

    public record Banner(String kind, String severity, boolean dismissible, BannerParams params) {
    }

    /**
     * PLAN-07a: {@code canMakeFirstPayment} = {@code POST /first-payment} would start a charge now (7.13). PLAN-08c: {@code lockReason}
     * = why a store awaiting its first payment is locked (PAYMENT_REQUIRED, ACTIVATION_REQUIRED, PAYMENTS_UNAVAILABLE), null otherwise.
     */
    public record Actions(boolean canChangePlan, boolean canCancel, boolean canReactivate, boolean canUpdateCard,
                          boolean canRetryPayment, boolean canSubscribe, boolean canMakeFirstPayment, String lockReason) {
    }

    /** {@code BillingSummary} (view FULL, ADMIN). */
    @JsonPropertyOrder({"view", "serverTime", "billingEnabled", "billingMode", "plan", "interval", "state", "trialEndsAt", "currentPeriod",
            "cancelEffectiveAt", "complimentaryUntil", "nextBilling", "lockedPricePesewas", "grace", "pendingChange", "priceChange",
            "card", "actions", "banners", "version"})
    public record BillingSummary(String view, Instant serverTime, boolean billingEnabled, String billingMode, PlanRef plan,
                                 String interval, State state, Instant trialEndsAt, Period currentPeriod, Instant cancelEffectiveAt,
                                 Instant complimentaryUntil, NextBilling nextBilling, long lockedPricePesewas, Grace grace,
                                 PendingChange pendingChange, PriceChange priceChange, Card card, Actions actions, List<Banner> banners,
                                 int version) {
    }

    /** {@code BillingBannerView} (view BANNER, FRONT_DESK): the access state and the non-financial banners only. */
    public record BillingBannerView(String view, Instant serverTime, String accessState, List<Banner> banners) {
    }

    public record DocRef(long id, String type, String number) {
    }

    @JsonPropertyOrder({"id", "reference", "purpose", "status", "amountPesewas", "currency", "attemptNo", "planCode", "planName", "interval",
            "periodStart", "periodEnd", "createdAt", "paidAt", "failureCode", "refundedPesewas", "documents"})
    public record PaymentView(long id, String reference, String purpose, String status, long amountPesewas, String currency, int attemptNo,
                              String planCode, String planName, String interval, Instant periodStart, Instant periodEnd, Instant createdAt,
                              Instant paidAt, String failureCode, long refundedPesewas, List<DocRef> documents) {
    }

    // -------------------------------------------------------------------------------------------------- plan change

    public record PlanSide(long planId, String planCode, String planName, String interval, long pricePesewas) {
    }

    public record Proration(Instant periodStart, Instant periodEnd, Instant changeAt, long periodSeconds, long remainingSeconds,
                            long priceDifferencePesewas, long chargeNetPesewas, long chargeTaxPesewas, long chargeNowPesewas) {
    }

    public record LimitChange(String featureKey, Integer from, Integer to, long used, boolean overLimit) {
        @Override
        public String toString() {
            return "LimitChange[from=" + from + ", to=" + to + ", used=" + used + ", overLimit=" + overLimit + "]";
        }
    }

    public record EntitlementChanges(List<String> gained, List<String> lost, List<LimitChange> limitChanges) {
    }

    @JsonPropertyOrder({"classification", "timing", "effectiveAt", "inTrial", "from", "to", "chargeNowPesewas", "proration", "nextBilling",
            "entitlementChanges", "overLimitFeatures", "clearsPendingChange", "replacesPendingChange", "previewToken", "expiresAt",
            "subscriptionVersion"})
    public record ChangePreview(String classification, String timing, Instant effectiveAt, boolean inTrial, PlanSide from, PlanSide to,
                                long chargeNowPesewas, Proration proration, NextBilling nextBilling, EntitlementChanges entitlementChanges,
                                List<String> overLimitFeatures, boolean clearsPendingChange, PendingChange replacesPendingChange,
                                String previewToken, Instant expiresAt, int subscriptionVersion) {
        /** Carries the single-use preview token: never printed. */
        @Override
        public String toString() {
            return "ChangePreview[" + classification + ", version=" + subscriptionVersion + "]";
        }
    }

    public record ChangeResult(String outcome, String classification, PaymentView payment, BillingSummary summary) {
    }

    public record RetryPaymentResult(PaymentView payment, BillingSummary summary) {
    }

    public record SubscribeResult(String outcome, PaymentView payment, BillingSummary summary) {
    }

    public record CancelResult(Instant cancelEffectiveAt, BillingSummary summary) {
    }

    // -------------------------------------------------------------------------------------------------- card

    public record CardView(Card card, String billingMode) {
    }

    public record CardCheckout(String checkoutUrl, String reference, long verificationAmountPesewas, String currency, Instant expiresAt) {
    }

    public record CardVerifyResult(Card card, boolean verificationRefunded, PaymentView retryPayment, BillingSummary summary) {
    }
}
