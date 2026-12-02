package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.exception.ResourceNotFoundException;
import com.example.perfume_budget.exception.RetryAfterApiCodeException;
import org.springframework.http.HttpStatus;

import java.util.Map;

/** The coded billing errors of docs/api/billing.md 17.3 and errors.md (exact codes and texts). */
public final class BillingErrors {

    public static final String BILLING_SETTINGS_VERSION_CONFLICT = "BILLING_SETTINGS_VERSION_CONFLICT";
    public static final String CREDENTIALS_VERSION_CONFLICT = "CREDENTIALS_VERSION_CONFLICT";
    public static final String CREDENTIALS_NOT_CONFIGURED = "CREDENTIALS_NOT_CONFIGURED";
    public static final String PROVIDER_UNAVAILABLE = "PROVIDER_UNAVAILABLE";

    private BillingErrors() {
    }

    /** 409, nothing written, never the generic 503 TRY_AGAIN. */
    public static ApiCodeException settingsVersionConflict(long expected, long current) {
        return new ApiCodeException(HttpStatus.CONFLICT, BILLING_SETTINGS_VERSION_CONFLICT,
                "Billing settings were changed by someone else. Reload and review.",
                Map.of("expectedVersion", expected, "currentVersion", current));
    }

    public static ApiCodeException credentialsVersionConflict(long expected, long current) {
        return new ApiCodeException(HttpStatus.CONFLICT, CREDENTIALS_VERSION_CONFLICT,
                "The credentials were changed by someone else. Reload and review.",
                Map.of("expectedVersion", expected, "currentVersion", current));
    }

    public static ApiCodeException credentialsNotConfigured() {
        return new ApiCodeException(HttpStatus.CONFLICT, CREDENTIALS_NOT_CONFIGURED, "No keys are stored for this environment.");
    }

    /** 503 with Retry-After: Paystack unreachable, circuit open, or a checkout URL off the allowed host. */
    public static ApiCodeException providerUnavailable() {
        return new RetryAfterApiCodeException(HttpStatus.SERVICE_UNAVAILABLE, PROVIDER_UNAVAILABLE,
                "The payment provider is not reachable right now. Try again shortly.", 5);
    }

    /** 409 BILLING_MANAGED: the PLAN-01 bridge on a tenant billed through Paystack (billing.md 3.3). */
    public static ApiCodeException billingManaged() {
        return new ApiCodeException(HttpStatus.CONFLICT, "BILLING_MANAGED",
                "This tenant is billed through Paystack; change it with the billing actions.");
    }

    /** 409 ACTION_NOT_ALLOWED (billing.md 17.3) for an admin action the state function refuses. */
    public static ApiCodeException actionNotAllowed(String action, String lifecycleStatus, String accessState) {
        java.util.Map<String, Object> extra = new java.util.LinkedHashMap<>();
        extra.put("action", action);
        extra.put("lifecycleStatus", lifecycleStatus);
        extra.put("accessState", accessState);
        return new ApiCodeException(HttpStatus.CONFLICT, "ACTION_NOT_ALLOWED",
                "This action is not allowed for the subscription's current state.", extra);
    }

    /** An environment that is neither {@code test} nor {@code live}. */
    public static ResourceNotFoundException unknownEnvironment() {
        return new ResourceNotFoundException("Not found");
    }

    // ------------------------------------------------------------------------------------------ BILL-03 member codes (billing.md 17.3)

    /** 409 BILLING_NOT_CONFIGURED: billing is switched off or the active environment has no verified keys. */
    public static ApiCodeException billingNotConfigured() {
        return new ApiCodeException(HttpStatus.CONFLICT, "BILLING_NOT_CONFIGURED", "Billing is not enabled for this platform.");
    }

    /** 409 CARD_REQUIRED: the action needs a card on file. */
    public static ApiCodeException cardRequired() {
        return new ApiCodeException(HttpStatus.CONFLICT, "CARD_REQUIRED", "Add a card first.");
    }

    /** 409 PAYMENT_PENDING: a charge is already in flight for the subscription. */
    public static ApiCodeException paymentPending(Long paymentId) {
        java.util.Map<String, Object> extra = new java.util.LinkedHashMap<>();
        if (paymentId != null) {
            extra.put("paymentId", paymentId);
        }
        return new ApiCodeException(HttpStatus.CONFLICT, "PAYMENT_PENDING", "A payment is already being processed. Try again in a moment.", extra);
    }

    /**
     * 409 PAYMENT_PENDING with {@code reason: PAYMENT_UNDER_REVIEW} (billing.md 17.3): the payment that holds the one in-flight slot is
     * FLAGGED (a verified mismatch). Nothing retries, re-sends or re-verifies it; the platform resolves it in the console (11.10), so a
     * client must not poll for it.
     */
    public static ApiCodeException paymentUnderReview(Long paymentId) {
        java.util.Map<String, Object> extra = new java.util.LinkedHashMap<>();
        if (paymentId != null) {
            extra.put("paymentId", paymentId);
        }
        extra.put("reason", "PAYMENT_UNDER_REVIEW");
        return new ApiCodeException(HttpStatus.CONFLICT, "PAYMENT_PENDING", "Your payment is under review. No further action is needed; contact support if you have questions.", extra);
    }

    /** {@link #paymentPending} or, when the in-flight payment is flagged, {@link #paymentUnderReview}. */
    public static ApiCodeException paymentPending(Long paymentId, com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository payments) {
        boolean flagged = paymentId != null && payments.findById(paymentId).map(com.example.perfume_budget.platform.billing.ledger.Payment::flagged).orElse(false);
        return flagged ? paymentUnderReview(paymentId) : paymentPending(paymentId);
    }

    /** 409 CHANGE_NOT_ALLOWED with the reason enum of the contract. */
    public static ApiCodeException changeNotAllowed(String reason) {
        String text = switch (reason) {
            case "PAYMENT_OVERDUE" -> "Pay the overdue amount before changing plan.";
            case "MANUAL_MODE" -> "Add a card before changing plan.";
            case "ENDED" -> "This subscription has ended. Subscribe again.";
            case "COMPLIMENTARY" -> "A complimentary plan cannot be changed here.";
            case "PLAN_NOT_PURCHASABLE" -> "This plan is not available.";
            case "UPGRADE_WITH_INTERVAL_CHANGE" -> "Upgrade first, then change the billing interval.";
            case "TRIAL_ENDED" -> "Your trial has ended.";
            case "NOTHING_DUE" -> "There is nothing to pay right now.";
            default -> "This change is not allowed right now.";
        };
        return new ApiCodeException(HttpStatus.CONFLICT, "CHANGE_NOT_ALLOWED", text, java.util.Map.of("reason", reason));
    }

    /** 409 PRICE_CHANGED: the preview is stale (price or plan availability); re-preview with the new numbers. */
    public static ApiCodeException priceChanged(String reason, Long newPricePesewas, Long chargeNowPesewas) {
        java.util.Map<String, Object> extra = new java.util.LinkedHashMap<>();
        extra.put("reason", reason);
        if (newPricePesewas != null) {
            extra.put("newPricePesewas", newPricePesewas);
        }
        if (chargeNowPesewas != null) {
            extra.put("chargeNowPesewas", chargeNowPesewas);
        }
        return new ApiCodeException(HttpStatus.CONFLICT, "PRICE_CHANGED", "The price changed since you previewed it. Review the new amount.", extra);
    }

    /** 400 PREVIEW_TOKEN_INVALID: missing, malformed, tampered, expired, used or another tenant's token. */
    public static ApiCodeException previewTokenInvalid() {
        return new ApiCodeException(HttpStatus.BAD_REQUEST, "PREVIEW_TOKEN_INVALID", "This preview is invalid or has expired. Preview the change again.");
    }

    /** 409 SUBSCRIPTION_VERSION_CONFLICT. */
    public static ApiCodeException subscriptionVersionConflict(long expected, long current) {
        return new ApiCodeException(HttpStatus.CONFLICT, "SUBSCRIPTION_VERSION_CONFLICT",
                "The subscription changed since you loaded it. Reload and review.",
                java.util.Map.of("expectedVersion", expected, "currentVersion", current));
    }

    /** 409 PENDING_CHANGE_CONFLICT: a concurrent write won the one-pending-change slot. */
    public static ApiCodeException pendingChangeConflict() {
        return new ApiCodeException(HttpStatus.CONFLICT, "PENDING_CHANGE_CONFLICT", "Another change was made at the same time. Review the subscription and try again.");
    }

    /** 409 ALREADY_SUBSCRIBED: {@code subscribe} while a live subscription exists (7.5). */
    public static ApiCodeException alreadySubscribed() {
        return new ApiCodeException(HttpStatus.CONFLICT, "ALREADY_SUBSCRIBED", "You already have a subscription.");
    }

    /** 409 USE_SUBSCRIBE: reactivate after the subscription ended. */
    public static ApiCodeException useSubscribe() {
        return new ApiCodeException(HttpStatus.CONFLICT, "USE_SUBSCRIBE", "This subscription has ended. Subscribe again.");
    }

    /** 409 PAYMENT_FAILED: the plan-change charge was declined; nothing changed, no grace (BR-07). */
    public static ApiCodeException paymentFailed(Object paymentView) {
        return new ApiCodeException(HttpStatus.CONFLICT, "PAYMENT_FAILED", "The payment was declined. The plan was not changed. Update your card and try again.",
                java.util.Map.of("payment", paymentView));
    }

    /** PLAN-07a (billing.md 7.13.3): a declined first payment; the store stays locked and the member may pay again. */
    public static final String FIRST_PAYMENT_DECLINED = "The payment was declined. Your store stays locked until a payment succeeds. Update your card and try again.";

    public static ApiCodeException firstPaymentFailed(Object paymentView) {
        return new ApiCodeException(HttpStatus.CONFLICT, "PAYMENT_FAILED", FIRST_PAYMENT_DECLINED, java.util.Map.of("payment", paymentView));
    }

    public static ApiCodeException idempotencyKeyRequired() {
        return new ApiCodeException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required.");
    }

    public static ApiCodeException idempotencyKeyInvalid() {
        return new ApiCodeException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_INVALID",
                "Idempotency-Key must be 8 to 64 characters of letters, digits and . _ : -");
    }

    public static ApiCodeException idempotencyKeyReused() {
        return new ApiCodeException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED", "This Idempotency-Key was already used with a different request.");
    }

    /** 404 with the SAME body as a missing record (S5). */
    public static ResourceNotFoundException notFound() {
        return new ResourceNotFoundException("Billing record not found");
    }

    // ------------------------------------------------------------------------------------------ BILL-06 refund codes (billing.md 7.10, 17.3)

    /** 409 REFUND_NOT_ALLOWED with the reason enum of the contract. */
    public static ApiCodeException refundNotAllowed(String reason) {
        String text = switch (reason) {
            case "PAYMENT_NOT_SUCCESSFUL" -> "Only a successful payment can be refunded.";
            case "CARD_VERIFY" -> "A card verification hold cannot be refunded here.";
            case "WINDOW_EXPIRED" -> "This payment is outside the refund window.";
            case "WRONG_ENVIRONMENT" -> "This payment belongs to the other Paystack environment.";
            default -> "Nothing is left to refund on this payment.";
        };
        return new ApiCodeException(HttpStatus.CONFLICT, "REFUND_NOT_ALLOWED", text, java.util.Map.of("reason", reason));
    }

    /** 409 REFUND_EXCEEDS_REMAINING with what is left. */
    public static ApiCodeException refundExceedsRemaining(long remainingPesewas) {
        return new ApiCodeException(HttpStatus.CONFLICT, "REFUND_EXCEEDS_REMAINING",
                "The refund is more than what is left to refund on this payment.", java.util.Map.of("remainingPesewas", remainingPesewas));
    }

    /** 409 PAYMENT_NOT_RELEASABLE (billing.md 11.10) with the reason enum. */
    public static ApiCodeException paymentNotReleasable(String reason) {
        String text = reason.equals("TOO_RECENT") ? "This payment is still being resolved automatically. Release it only after it has been in flight for 24 hours."
                : "This payment is not in flight, so there is nothing to release.";
        return new ApiCodeException(HttpStatus.CONFLICT, "PAYMENT_NOT_RELEASABLE", text, java.util.Map.of("reason", reason));
    }
}
