package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.dto.CustomApiResponse;
import com.example.perfume_budget.platform.auth.PlatformPrincipal;
import com.example.perfume_budget.platform.billing.BillingAdminThrottle;
import com.example.perfume_budget.platform.billing.RedactedBody;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

/**
 * The platform billing console (billing.md 11.1 - 11.6, 11.10): the subscription list and detail, the manual actions, complimentary
 * plans, the merged history, refunds and the release of a held payment. SUPER_ADMIN only on every route (class level
 * {@code @PreAuthorize} plus the {@code /api/v1/platform/**} matcher); writes accept {@code application/json} only. Check order (17.1):
 * authorization, throttle, body validation (400, the {@code Idempotency-Key} header included), tenant or payment lookup (404), then the
 * state, version and idempotency checks (409), then the provider. Every write binds a {@link RedactedBody}; a reason can carry personal
 * data and nothing may log it. Money and access writes carry an {@code Idempotency-Key} and replay their first answer.
 */
@RestController
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequestMapping("/api/v1/platform/billing")
public class PlatformBillingConsoleController {

    private final SubscriptionConsoleService console;
    private final AdminActionService actions;
    private final ComplimentaryService complimentary;
    private final PlatformRefundService refunds;
    private final PaymentReleaseService releases;
    private final AdminIdempotency idempotency;
    private final BillingAdminThrottle throttle;
    private final BillingSettingsService settings;
    private final com.example.perfume_budget.platform.billing.BillingClock clock;
    private final ObjectMapper mapper;

    public PlatformBillingConsoleController(SubscriptionConsoleService console, AdminActionService actions, ComplimentaryService complimentary,
                                            PlatformRefundService refunds, PaymentReleaseService releases, AdminIdempotency idempotency,
                                            BillingAdminThrottle throttle, BillingSettingsService settings,
                                            com.example.perfume_budget.platform.billing.BillingClock clock, ObjectMapper mapper) {
        this.console = console;
        this.actions = actions;
        this.complimentary = complimentary;
        this.refunds = refunds;
        this.releases = releases;
        this.idempotency = idempotency;
        this.throttle = throttle;
        this.settings = settings;
        this.clock = clock;
        this.mapper = mapper;
    }

    // ------------------------------------------------------------------------------------------------------------ reads

    @GetMapping("/subscriptions")
    public ResponseEntity<CustomApiResponse<ConsoleViews.SubscriptionPage>> list(@RequestParam Map<String, String> params) {
        return noStore(CustomApiResponse.success(console.list(params)));
    }

    @GetMapping("/subscriptions/{slug}")
    public ResponseEntity<CustomApiResponse<ConsoleViews.SubscriptionDetail>> detail(@PathVariable String slug) {
        return noStore(CustomApiResponse.success(console.detail(slug)));
    }

    @GetMapping("/subscriptions/{slug}/history")
    public ResponseEntity<CustomApiResponse<ConsoleViews.HistoryPage>> history(@PathVariable String slug, @RequestParam(required = false) Integer page,
                                                                               @RequestParam(required = false) Integer size) {
        return noStore(CustomApiResponse.success(console.history(slug, page, size)));
    }

    // ------------------------------------------------------------------------------------------------------------ actions

    @PostMapping(path = "/subscriptions/{slug}/actions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> act(@PathVariable String slug, @RequestBody RedactedBody body,
                                        @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                        @AuthenticationPrincipal PlatformPrincipal actor) {
        throttle.action(actor);
        JsonNode request = RedactedBody.requireObject(body);
        AdminRequests.ActionRequest r = AdminRequests.action(request, clock.now());
        String k = r.needsIdempotencyKey() || key != null ? AdminIdempotency.requireKey(key) : null;
        ConsoleViews.TenantRef tenant = console.tenant(slug);
        BillingActor admin = BillingActor.admin(actor);
        if (k == null) {
            return answer(toAnswer(actions.perform(tenant, r, admin)));
        }
        return answer(idempotency.run(actor.id(), "pa:act:" + tenant.id(), k, request, () -> toAnswer(actions.perform(tenant, r, admin))));
    }

    @PostMapping(path = "/subscriptions/{slug}/complimentary", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> grant(@PathVariable String slug, @RequestBody RedactedBody body,
                                          @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                          @AuthenticationPrincipal PlatformPrincipal actor) {
        throttle.action(actor);
        JsonNode request = RedactedBody.requireObject(body);
        AdminRequests.GrantRequest r = AdminRequests.grant(request, clock.now());
        String k = AdminIdempotency.requireKey(key);
        ConsoleViews.TenantRef tenant = console.tenant(slug);
        BillingActor admin = BillingActor.admin(actor);
        return answer(idempotency.run(actor.id(), "pa:comp:" + tenant.id(), k, request,
                () -> toAnswer(200, complimentary.grant(tenant, r, admin))));
    }

    @DeleteMapping(path = "/subscriptions/{slug}/complimentary", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> end(@PathVariable String slug, @RequestBody RedactedBody body,
                                        @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                        @AuthenticationPrincipal PlatformPrincipal actor) {
        throttle.action(actor);
        JsonNode request = RedactedBody.requireObject(body);
        AdminRequests.EndRequest r = AdminRequests.end(request);
        String k = AdminIdempotency.requireKey(key);
        ConsoleViews.TenantRef tenant = console.tenant(slug);
        BillingActor admin = BillingActor.admin(actor);
        return answer(idempotency.run(actor.id(), "pa:compend:" + tenant.id(), k, request,
                () -> toAnswer(200, complimentary.end(tenant, r, admin))));
    }

    // ------------------------------------------------------------------------------------------------------------ payments

    @PostMapping(path = "/payments/{id}/refund", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> refund(@PathVariable long id, @RequestBody RedactedBody body,
                                           @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                           @AuthenticationPrincipal PlatformPrincipal actor) {
        throttle.refund(actor);
        JsonNode request = RedactedBody.requireObject(body);
        AdminRequests.RefundRequest r = AdminRequests.refund(request);
        refunds.requireConfirmation(r, settings.current());
        String k = AdminIdempotency.requireKey(key);
        var target = refunds.target(id, r); // 404, and the flagged cancelSubscription 400, before the key is taken (BILL-07c AC6)
        BillingActor admin = BillingActor.admin(actor);
        return answer(idempotency.run(actor.id(), "pa:refund:" + id, k, request, () -> {
            PlatformRefundService.Result res = refunds.refund(target, r, admin);
            return new ConsoleViews.Answer(res.status(), mapper.valueToTree(CustomApiResponse.success(res.body())));
        }));
    }

    @PostMapping(path = "/payments/{id}/release", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> release(@PathVariable long id, @RequestBody RedactedBody body,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                            @AuthenticationPrincipal PlatformPrincipal actor) {
        throttle.action(actor);
        JsonNode request = RedactedBody.requireObject(body);
        AdminRequests.ReasonRequest r = AdminRequests.reasonOnly(request);
        String k = AdminIdempotency.requireKey(key);
        BillingActor admin = BillingActor.admin(actor);
        return answer(idempotency.run(actor.id(), "pa:release:" + id, k, request, () -> new ConsoleViews.Answer(200,
                mapper.valueToTree(CustomApiResponse.success(releases.release(id, r.reason(), admin))))));
    }

    // ------------------------------------------------------------------------------------------------------------ helpers

    private ConsoleViews.Answer toAnswer(AdminActionService.Result res) {
        return toAnswer(res.status(), res.detail());
    }

    private ConsoleViews.Answer toAnswer(int status, ConsoleViews.SubscriptionDetail detail) {
        return new ConsoleViews.Answer(status, mapper.valueToTree(CustomApiResponse.success(detail)));
    }

    private static ResponseEntity<JsonNode> answer(ConsoleViews.Answer a) {
        return ResponseEntity.status(HttpStatus.valueOf(a.status())).header("Cache-Control", "no-store").body(a.body());
    }

    private static <T> ResponseEntity<CustomApiResponse<T>> noStore(CustomApiResponse<T> body) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(body);
    }
}
