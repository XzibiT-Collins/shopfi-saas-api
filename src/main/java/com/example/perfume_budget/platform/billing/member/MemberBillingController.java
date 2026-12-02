package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.dto.CustomApiResponse;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.card.CardHasher;
import com.example.perfume_budget.platform.billing.member.MemberViews.BillingSummary;
import com.example.perfume_budget.platform.billing.member.MemberViews.CancelResult;
import com.example.perfume_budget.platform.billing.member.MemberViews.CardCheckout;
import com.example.perfume_budget.platform.billing.member.MemberViews.CardVerifyResult;
import com.example.perfume_budget.platform.billing.member.MemberViews.CardView;
import com.example.perfume_budget.platform.billing.member.MemberViews.RetryPaymentResult;
import com.example.perfume_budget.platform.billing.member.MemberViews.SubscribeResult;
import com.example.perfume_budget.platform.billing.member.MemberViews.ChangePreview;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.plan.PlainText;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The member billing API of the tenant owner (billing.md section 9, BILL-03). The tenant is ALWAYS the request's resolved tenant,
 * never a parameter (S5); every route is ADMIN only except the summary, whose FRONT_DESK view is the banner subset. Billing
 * endpoints are never plan-gated, never answer 402 and work while the tenant is READ_ONLY (17.2); responses are never cached.
 * Money POSTs need an {@code Idempotency-Key}; throttles are per tenant (section 18).
 */
@RestController
@RequestMapping("/api/v1/admin/billing")
public class MemberBillingController {

    private static final String CHANGES = "changes";
    private static final String SUBSCRIBE = "subscribe";
    private static final String FIRST_PAYMENT = "first-payment";

    private final MemberCaller callers;
    private final MemberSummaryService summaries;
    private final PlanChangeService changes;
    private final MemberLifecycleService lifecycle;
    private final MemberCardService cards;
    private final MemberRecoveryService recovery;
    private final MemberBillingThrottle throttle;
    private final MemberIdempotency idempotency;
    private final ObjectMapper json;

    public MemberBillingController(MemberCaller callers, MemberSummaryService summaries, PlanChangeService changes,
                                   MemberLifecycleService lifecycle, MemberCardService cards, MemberRecoveryService recovery, MemberBillingThrottle throttle,
                                   MemberIdempotency idempotency, ObjectMapper json) {
        this.callers = callers;
        this.summaries = summaries;
        this.changes = changes;
        this.lifecycle = lifecycle;
        this.cards = cards;
        this.recovery = recovery;
        this.throttle = throttle;
        this.idempotency = idempotency;
        this.json = json;
    }

    /** Bodies are validated BY HAND after authorization: bean validation of an argument would answer 400 before the 403 (billing.md 17.1). */
    public record PreviewRequest(Long planId, BillingInterval interval) {
    }

    public record ChangeBody(String previewToken) {
        /** A preview token is a bearer value: never printed. */
        @Override
        public String toString() {
            return "ChangeBody[**redacted**]";
        }
    }

    public record CardVerifyBody(String reference) {
    }

    public record CancelBody(String reason) {
    }

    public record SubscribeBody(Long planId, BillingInterval interval) {
    }

    private static final java.util.regex.Pattern REFERENCE = java.util.regex.Pattern.compile("^sub-card-[tl]-[a-z0-9]{24}$");

    private static void failIfAny(Map<String, String> errors) {
        if (!errors.isEmpty()) {
            throw new com.example.perfume_budget.platform.plan.PlanValidationException(errors);
        }
    }

    private static <T> ResponseEntity<CustomApiResponse<T>> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(CustomApiResponse.success(body));
    }

    // ------------------------------------------------------------------------------------------------------ summary

    /** ADMIN: the full {@code BillingSummary}; FRONT_DESK: the {@code BillingBannerView} (access state and non-financial banners). */
    @PreAuthorize("hasAnyRole('ADMIN','FRONT_DESK')")
    @GetMapping("/summary")
    public ResponseEntity<CustomApiResponse<Object>> summary(Authentication auth) {
        MemberCaller.Caller c = callers.caller();
        boolean admin = auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        Object view = admin ? summaries.full(c.tenantId()) : summaries.banner(c.tenantId());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(CustomApiResponse.success(view));
    }

    // ------------------------------------------------------------------------------------------------------ card

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/card")
    public ResponseEntity<CustomApiResponse<CardView>> card() {
        return ok(cards.view(callers.caller()));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/card/initialize")
    public ResponseEntity<CustomApiResponse<CardCheckout>> cardInitialize() {
        MemberCaller.Caller c = callers.caller();
        throttle.cardInit(c.tenantId());
        return ok(cards.initialize(c));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/card/verify")
    public ResponseEntity<CustomApiResponse<CardVerifyResult>> cardVerify(@RequestBody(required = false) CardVerifyBody body) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (body == null || body.reference() == null || !REFERENCE.matcher(body.reference()).matches()) {
            errors.put("reference", "must be a card checkout reference");
        }
        failIfAny(errors);
        MemberCaller.Caller c = callers.caller();
        throttle.cardVerify(c.tenantId());
        return ok(cards.verify(c, body.reference()));
    }

    // ------------------------------------------------------------------------------------------------------ plan changes

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/changes/preview")
    public ResponseEntity<CustomApiResponse<ChangePreview>> preview(@RequestBody(required = false) PreviewRequest body) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (body == null || body.planId() == null) {
            errors.put("planId", "must not be null");
        }
        if (body == null || body.interval() == null) {
            errors.put("interval", "must not be null");
        }
        failIfAny(errors);
        MemberCaller.Caller c = callers.caller();
        throttle.preview(c.tenantId());
        return ok(changes.preview(c, body.planId(), body.interval()));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/changes")
    public ResponseEntity<String> change(@RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                         @RequestBody ChangeBody body) throws JsonProcessingException {
        String key = MemberIdempotency.requireKey(idempotencyKey);
        String token = body == null ? null : body.previewToken();
        if (token == null || token.isBlank()) {
            throw BillingErrors.previewTokenInvalid();
        }
        MemberCaller.Caller c = callers.caller();
        throttle.change(c.tenantId());
        Optional<MemberIdempotency.Stored> replay = idempotency.begin(c.tenantId(), CHANGES, key, CardHasher.sha256(token));
        if (replay.isPresent()) {
            return raw(replay.get().status(), replay.get().body());
        }
        try {
            PlanChangeService.Result r = changes.apply(c, token);
            String out = json.writeValueAsString(CustomApiResponse.success(r.body()));
            idempotency.complete(c.tenantId(), CHANGES, key, r.status(), out);
            return raw(r.status(), out);
        } catch (ApiCodeException e) {
            if ("PAYMENT_FAILED".equals(e.getCode())) { // a charge was attempted and declined: replay THIS answer, never charge again
                String out = json.writeValueAsString(CustomApiResponse.error(e.getMessage(), e.body()));
                idempotency.complete(c.tenantId(), CHANGES, key, e.getStatus().value(), out);
                return raw(e.getStatus().value(), out);
            }
            idempotency.abandon(c.tenantId(), CHANGES, key);
            throw e;
        } catch (RuntimeException e) {
            idempotency.abandon(c.tenantId(), CHANGES, key);
            throw e;
        }
    }

    private static ResponseEntity<String> raw(int status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(body);
    }

    // ------------------------------------------------------------------------------------------------------ recovery

    /** One charge attempt now with the card on file (8.6): 202, throttled (3 per 10 minutes, 60 seconds apart). */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/retry-payment")
    public ResponseEntity<CustomApiResponse<RetryPaymentResult>> retryPayment() {
        MemberCaller.Caller c = callers.caller();
        throttle.retry(c.tenantId());
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(CustomApiResponse.success(recovery.retryNow(c)));
    }

    /** A new subscription after the previous one ended (7.5): charged now, 200 APPLIED / 202 PAYMENT_PENDING, a decline is 409 PAYMENT_FAILED. */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/subscribe")
    public ResponseEntity<String> subscribe(@RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                            @RequestBody(required = false) SubscribeBody body) throws JsonProcessingException {
        String key = MemberIdempotency.requireKey(idempotencyKey);
        Map<String, String> errors = new LinkedHashMap<>();
        if (body == null || body.planId() == null) {
            errors.put("planId", "must not be null");
        }
        if (body == null || body.interval() == null) {
            errors.put("interval", "must not be null");
        }
        failIfAny(errors);
        MemberCaller.Caller c = callers.caller();
        throttle.change(c.tenantId());
        Optional<MemberIdempotency.Stored> replay = idempotency.begin(c.tenantId(), SUBSCRIBE, key,
                CardHasher.sha256(body.planId() + ":" + body.interval().name()));
        if (replay.isPresent()) {
            return raw(replay.get().status(), replay.get().body());
        }
        try {
            SubscribeResult r = recovery.subscribe(c, body.planId(), body.interval());
            String out = json.writeValueAsString(CustomApiResponse.success(r));
            int status = "APPLIED".equals(r.outcome()) ? 200 : 202;
            idempotency.complete(c.tenantId(), SUBSCRIBE, key, status, out);
            return raw(status, out);
        } catch (ApiCodeException e) {
            if ("PAYMENT_FAILED".equals(e.getCode())) { // a charge was attempted and declined: replay THIS answer, never charge again
                String out = json.writeValueAsString(CustomApiResponse.error(e.getMessage(), e.body()));
                idempotency.complete(c.tenantId(), SUBSCRIBE, key, e.getStatus().value(), out);
                return raw(e.getStatus().value(), out);
            }
            idempotency.abandon(c.tenantId(), SUBSCRIBE, key);
            throw e;
        } catch (RuntimeException e) {
            idempotency.abandon(c.tenantId(), SUBSCRIBE, key);
            throw e;
        }
    }

    /**
     * PLAN-07a (billing.md 7.13): the first payment of a store created without a free trial (AWAITING_PAYMENT / LOCKED), with the card
     * on file. No body. 200 APPLIED (the store is open) / 202 PAYMENT_PENDING; a decline is 409 PAYMENT_FAILED (replayed for the same
     * key, never charged again); throttled like subscribe.
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/first-payment")
    public ResponseEntity<String> firstPayment(@RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey)
            throws JsonProcessingException {
        String key = MemberIdempotency.requireKey(idempotencyKey);
        MemberCaller.Caller c = callers.caller();
        throttle.change(c.tenantId());
        Optional<MemberIdempotency.Stored> replay = idempotency.begin(c.tenantId(), FIRST_PAYMENT, key, CardHasher.sha256(FIRST_PAYMENT));
        if (replay.isPresent()) {
            return raw(replay.get().status(), replay.get().body());
        }
        try {
            SubscribeResult r = recovery.firstPayment(c);
            String out = json.writeValueAsString(CustomApiResponse.success(r));
            int status = "APPLIED".equals(r.outcome()) ? 200 : 202;
            idempotency.complete(c.tenantId(), FIRST_PAYMENT, key, status, out);
            return raw(status, out);
        } catch (ApiCodeException e) {
            if ("PAYMENT_FAILED".equals(e.getCode())) { // a charge was attempted and declined: replay THIS answer, never charge again
                String out = json.writeValueAsString(CustomApiResponse.error(e.getMessage(), e.body()));
                idempotency.complete(c.tenantId(), FIRST_PAYMENT, key, e.getStatus().value(), out);
                return raw(e.getStatus().value(), out);
            }
            idempotency.abandon(c.tenantId(), FIRST_PAYMENT, key);
            throw e;
        } catch (RuntimeException e) {
            idempotency.abandon(c.tenantId(), FIRST_PAYMENT, key);
            throw e;
        }
    }

    // ------------------------------------------------------------------------------------------------------ cancel

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/cancel")
    public ResponseEntity<CustomApiResponse<CancelResult>> cancel(@RequestBody(required = false) CancelBody body) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (body != null && body.reason() != null && (body.reason().length() > 500 || !PlainText.Validator.isPlain(body.reason()))) {
            errors.put("reason", "must be plain text of at most 500 characters");
        }
        failIfAny(errors);
        MemberCaller.Caller c = callers.caller();
        throttle.cancel(c.tenantId());
        String reason = body == null || body.reason() == null || body.reason().isBlank() ? null : body.reason().strip();
        return ok(lifecycle.cancel(c, reason));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/reactivate")
    public ResponseEntity<CustomApiResponse<BillingSummary>> reactivate() {
        MemberCaller.Caller c = callers.caller();
        throttle.cancel(c.tenantId());
        return ok(lifecycle.reactivate(c));
    }
}
