package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.dto.CustomApiResponse;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.platform.auth.PlatformPrincipal;
import com.example.perfume_budget.platform.billing.BillingAdminThrottle;
import com.example.perfume_budget.platform.billing.RedactedBody;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.DocumentView;
import com.example.perfume_budget.platform.billing.ops.BillingOpsService;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import com.example.perfume_budget.utils.CheckoutFingerprint;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The console's documents of every tenant, the PDF, the resend and the personal-data redaction (billing.md 10.6, 11.7, 11.8): SUPER_ADMIN
 * only. The redaction body is bound as a {@link RedactedBody} (a free-text reason can carry personal data; nothing may log it).
 */
@RestController
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequestMapping("/api/v1/platform/billing")
public class PlatformBillingDocumentsController {

    private final DocumentService documents;
    private final RedactionService redactions;
    private final BillingAdminThrottle throttle;

    public PlatformBillingDocumentsController(DocumentService documents, RedactionService redactions, BillingAdminThrottle throttle) {
        this.documents = documents;
        this.redactions = redactions;
        this.throttle = throttle;
    }

    @GetMapping("/documents")
    public ResponseEntity<CustomApiResponse<DocumentModels.Page<DocumentView>>> list(
            @RequestParam(required = false) String tenant, @RequestParam(required = false) String type,
            @RequestParam(required = false) String number, @RequestParam(required = false) String from,
            @RequestParam(required = false) String to, @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        return MemberBillingDocumentsController.noStore(documents.platformDocuments(tenant, type, number, from, to, page, size));
    }

    @GetMapping("/documents/{id}")
    public ResponseEntity<CustomApiResponse<DocumentView>> detail(@PathVariable long id) {
        return MemberBillingDocumentsController.noStore(documents.platformDocument(id));
    }

    @GetMapping("/documents/{id}/pdf")
    public ResponseEntity<byte[]> pdf(@PathVariable long id) {
        return MemberBillingDocumentsController.pdfResponse(documents.platformPdf(id));
    }

    @PostMapping("/documents/{id}/resend")
    public ResponseEntity<CustomApiResponse<Map<String, Object>>> resend(@PathVariable long id, @AuthenticationPrincipal PlatformPrincipal actor) {
        throttle.action(actor);
        documents.platformResend(id);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(CustomApiResponse.success(Map.of("queued", true)));
    }

    @PostMapping(path = "/tenants/{slug}/personal-data-redaction", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CustomApiResponse<RedactionService.Result>> redact(
            @PathVariable String slug, @RequestBody RedactedBody body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @AuthenticationPrincipal PlatformPrincipal actor) {
        throttle.action(actor);
        JsonNode request = RedactedBody.requireObject(body);
        String k = key == null ? "" : key.strip();
        if (k.isEmpty()) {
            throw new ApiCodeException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "The Idempotency-Key header is required.");
        }
        if (!CheckoutFingerprint.IDEMPOTENCY_KEY.matcher(k).matches()) {
            throw new ApiCodeException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_INVALID",
                    "Idempotency-Key must be 8-64 characters of letters, digits, '.', '_', ':' or '-'.");
        }
        for (java.util.Iterator<String> it = request.fieldNames(); it.hasNext(); ) {
            String f = it.next();
            if (!f.equals("reason")) {
                throw new PlanValidationException(f, "unknown field");
            }
        }
        if (!request.has("reason")) {
            throw new PlanValidationException("reason", "is required");
        }
        JsonNode r = request.get("reason");
        String reason = BillingOpsService.requireReason(r.isTextual() ? r.textValue() : null);
        return ResponseEntity.ok(CustomApiResponse.success(redactions.redact(slug, reason, k, BillingActor.admin(actor))));
    }
}
