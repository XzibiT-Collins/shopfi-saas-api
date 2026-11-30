package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.dto.CustomApiResponse;
import com.example.perfume_budget.platform.billing.BillingAdminThrottle;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.DocumentView;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.PaymentView;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The member's billing history and documents (billing.md 9.7, 9.8, 10): ADMIN only (FRONT_DESK and CUSTOMER are 403), the tenant from the
 * TenantContext only, an id of another tenant is a 404 identical to a missing one. Never plan-gated; answers while the tenant is READ_ONLY.
 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
@RequestMapping("/api/v1/admin/billing")
public class MemberBillingDocumentsController {

    private final DocumentService documents;
    private final BillingAdminThrottle throttle;

    public MemberBillingDocumentsController(DocumentService documents, BillingAdminThrottle throttle) {
        this.documents = documents;
        this.throttle = throttle;
    }

    @GetMapping("/payments")
    public ResponseEntity<CustomApiResponse<DocumentModels.Page<PaymentView>>> payments(@RequestParam(required = false) Integer page,
                                                                                       @RequestParam(required = false) Integer size) {
        return noStore(documents.payments(page, size));
    }

    @GetMapping("/payments/{id}")
    public ResponseEntity<CustomApiResponse<PaymentView>> payment(@PathVariable long id) {
        return noStore(documents.payment(id));
    }

    @GetMapping("/documents")
    public ResponseEntity<CustomApiResponse<DocumentModels.Page<DocumentView>>> documents(@RequestParam(required = false) String type,
                                                                                         @RequestParam(required = false) Integer page,
                                                                                         @RequestParam(required = false) Integer size) {
        return noStore(documents.documents(type, page, size));
    }

    @GetMapping("/documents/{id}")
    public ResponseEntity<CustomApiResponse<DocumentView>> document(@PathVariable long id) {
        return noStore(documents.document(id));
    }

    @GetMapping("/documents/{id}/pdf")
    public ResponseEntity<byte[]> pdf(@PathVariable long id) {
        return pdfResponse(documents.pdf(id));
    }

    @PostMapping("/documents/{id}/resend")
    public ResponseEntity<CustomApiResponse<Map<String, Object>>> resend(@PathVariable long id) {
        throttle.documentResend(documents.currentTenantId());
        documents.resend(id);
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore()).body(CustomApiResponse.success(Map.of("queued", true)));
    }

    static <T> ResponseEntity<CustomApiResponse<T>> noStore(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(CustomApiResponse.success(data));
    }

    /** The headers of billing.md 10.4: PDF type, an attachment with a sanitised name, private no-store, nosniff. */
    static ResponseEntity<byte[]> pdfResponse(DocumentService.Rendered r) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, DocumentFileNames.contentDisposition(r.number()))
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .contentLength(r.bytes().length)
                .body(r.bytes());
    }
}
