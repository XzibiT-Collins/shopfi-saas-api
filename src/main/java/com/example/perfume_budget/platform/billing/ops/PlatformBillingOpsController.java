package com.example.perfume_budget.platform.billing.ops;

import com.example.perfume_budget.dto.CustomApiResponse;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.platform.auth.PlatformPrincipal;
import com.example.perfume_budget.platform.billing.BillingAdminThrottle;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.RedactedBody;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.recon.ReconciliationRunner;
import com.example.perfume_budget.platform.billing.recon.ReconciliationService;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

/**
 * SUPER_ADMIN console endpoints over the BILL-01b data (billing.md 11.5, 12.7, 13): the billing audit, webhook event health
 * and reconciliation. Never plan-gated (billing.md 17.2). Responses never carry a payload body, a secret or an authorization.
 */
@RestController
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequestMapping("/api/v1/platform")
public class PlatformBillingOpsController {

    private final BillingOpsService ops;
    private final ReconciliationService reconciliation;
    private final ReconciliationRunner runner;
    private final BillingSettingsService settings;
    private final BillingAdminThrottle throttle;
    private final com.example.perfume_budget.platform.billing.audit.BillingAuditService audit;
    private final com.example.perfume_budget.platform.billing.card.CardStepLimits cardLimits;

    public PlatformBillingOpsController(BillingOpsService ops, ReconciliationService reconciliation, ReconciliationRunner runner,
                                        BillingSettingsService settings, BillingAdminThrottle throttle,
                                        com.example.perfume_budget.platform.billing.audit.BillingAuditService audit,
                                        com.example.perfume_budget.platform.billing.card.CardStepLimits cardLimits) {
        this.cardLimits = cardLimits;
        this.ops = ops;
        this.reconciliation = reconciliation;
        this.runner = runner;
        this.settings = settings;
        this.throttle = throttle;
        this.audit = audit;
    }

    @GetMapping("/billing/audit")
    public ResponseEntity<CustomApiResponse<BillingOpsService.Paged>> audit(
            @RequestParam(required = false) String tenant, @RequestParam(required = false) String action,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(CustomApiResponse.success(ops.audit(tenant, action, from, to, page, size)));
    }

    @GetMapping("/tenants/{slug}/billing-audit")
    public ResponseEntity<CustomApiResponse<BillingOpsService.Paged>> tenantAudit(@PathVariable String slug,
                                                                                  @RequestParam(required = false) Integer page,
                                                                                  @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(CustomApiResponse.success(ops.audit(slug, null, null, null, page, size)));
    }

    @GetMapping("/billing/webhook-events")
    public ResponseEntity<CustomApiResponse<BillingOpsService.Paged>> events(
            @RequestParam(required = false) String environment, @RequestParam(required = false) String status,
            @RequestParam(required = false) String eventType, @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(CustomApiResponse.success(ops.webhookEvents(environment, status, eventType, page, size)));
    }

    @PostMapping("/billing/webhook-events/{id}/retry")
    public ResponseEntity<CustomApiResponse<Map<String, Object>>> retry(@PathVariable long id,
                                                                        @AuthenticationPrincipal PlatformPrincipal actor) {
        throttle.action(actor);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(CustomApiResponse.success(ops.retryEvent(id, BillingActor.admin(actor))));
    }

    @GetMapping("/billing/reconciliation/findings")
    public ResponseEntity<CustomApiResponse<BillingOpsService.Paged>> findings(
            @RequestParam(required = false) String status, @RequestParam(required = false) String type,
            @RequestParam(required = false) String environment, @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(CustomApiResponse.success(ops.findings(status, type, environment, page, size)));
    }

    @PostMapping(path = "/billing/reconciliation/findings/{id}/resolve", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CustomApiResponse<Map<String, Object>>> resolve(@PathVariable long id, @RequestBody RedactedBody body,
                                                                          @AuthenticationPrincipal PlatformPrincipal actor) {
        JsonNode request = RedactedBody.requireObject(body);
        throttle.action(actor);
        JsonNode r = request.get("reason");
        String reason = BillingOpsService.requireReason(r != null && r.isTextual() ? r.textValue() : null);
        reconciliation.resolve(id, reason, BillingActor.admin(actor), audit);
        return ResponseEntity.ok(CustomApiResponse.success(ops.finding(id)));
    }

    @GetMapping("/billing/reconciliation/runs")
    public ResponseEntity<CustomApiResponse<Map<String, Object>>> runs() {
        return ResponseEntity.ok(CustomApiResponse.success(ops.runs()));
    }

    @PostMapping(path = "/billing/reconciliation/run", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CustomApiResponse<ReconciliationService.Run>> run(@RequestBody RedactedBody body,
                                                                           @AuthenticationPrincipal PlatformPrincipal actor) {
        JsonNode request = RedactedBody.requireObject(body);
        throttle.reconcileRun(actor);
        BillingEnvironment env;
        JsonNode e = request.get("environment");
        if (e == null || e.isNull()) {
            env = settings.current().activeEnvironment();
        } else if (e.isTextual() && (e.textValue().equals("TEST") || e.textValue().equals("LIVE"))) {
            env = BillingEnvironment.valueOf(e.textValue());
        } else {
            throw new PlanValidationException("environment", "must be TEST or LIVE");
        }
        JsonNode f = request.get("full");
        if (f != null && !f.isNull() && !f.isBoolean()) {
            throw new PlanValidationException("full", "must be true or false");
        }
        try {
            ReconciliationService.Run run = reconciliation.start(env, f != null && f.asBoolean(false), "MANUAL");
            runner.submit(run);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(CustomApiResponse.success(run));
        } catch (ReconciliationService.InProgress ex) {
            throw new ApiCodeException(HttpStatus.CONFLICT, "RECONCILIATION_IN_PROGRESS", "A reconciliation run is already in progress.");
        }
    }

    /** The platform-wide card-step stop (billing.md 5.8): whether it is latched, since when, and the last resume. */
    @GetMapping("/billing/card-setup")
    public ResponseEntity<CustomApiResponse<Map<String, Object>>> cardSetup() {
        Map<String, Object> raw = cardLimits.state();
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("paused", raw.get("paused"));
        out.put("since", raw.get("since") == null ? null : ((java.sql.Timestamp) raw.get("since")).toInstant());
        out.put("resumedAt", raw.get("resumed_at") == null ? null : ((java.sql.Timestamp) raw.get("resumed_at")).toInstant());
        return ResponseEntity.ok(CustomApiResponse.success(out));
    }

    /** Resumes the card step after the platform stop. Audited (actor, reason); declines so far no longer count. */
    @PostMapping(path = "/billing/card-setup/resume", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CustomApiResponse<Map<String, Object>>> resumeCardSetup(@RequestBody RedactedBody body,
                                                                                  @AuthenticationPrincipal PlatformPrincipal actor) {
        JsonNode request = RedactedBody.requireObject(body);
        throttle.action(actor);
        JsonNode r = request.get("reason");
        String reason = BillingOpsService.requireReason(r != null && r.isTextual() ? r.textValue() : null);
        boolean was = cardLimits.resume(BillingActor.admin(actor), reason);
        return ResponseEntity.ok(CustomApiResponse.success(Map.of("paused", false, "wasPaused", was)));
    }
}
