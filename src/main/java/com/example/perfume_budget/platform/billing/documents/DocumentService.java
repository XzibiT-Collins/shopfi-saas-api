package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.exception.ResourceNotFoundException;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.DocumentView;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.PaymentView;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.Row;
import com.example.perfume_budget.platform.billing.documents.DocumentStore.Filter;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import com.example.perfume_budget.tenancy.TenantContext;
import com.example.perfume_budget.tenancy.TenantIdentity;
import com.example.perfume_budget.tenancy.TenantLinkBuilder;
import com.example.perfume_budget.tenancy.TenantScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The reads, the PDF and the resend of the billing documents for the member area ({@code /api/v1/admin/billing}) and the console
 * ({@code /api/v1/platform/billing}). A member call takes the tenant ONLY from the {@link TenantContext}; a document or payment id of
 * another tenant is answered exactly like a missing one (404, S5). Never plan-gated.
 */
@Service
@NotPlanGated(reason = "billing endpoints are never plan-gated (billing.md 17.2): master-scope reads of the billing ledger")
public class DocumentService {

    static final int MAX_SIZE = 100;
    static final int MAX_PAGE = 100_000;
    private static final AtomicLong RESEND = new AtomicLong();

    private final DocumentStore store;
    private final PdfDocumentRenderer renderer;
    private final BillingOutboxService outbox;
    private final TenantLinkBuilder links;
    private final JdbcTemplate jdbc;

    public DocumentService(DocumentStore store, PdfDocumentRenderer renderer, BillingOutboxService outbox, TenantLinkBuilder links, JdbcTemplate jdbc) {
        this.store = store;
        this.renderer = renderer;
        this.outbox = outbox;
        this.links = links;
        this.jdbc = jdbc;
    }

    /** The immutable id of the caller's tenant: from the TenantContext only, never a parameter. */
    public long currentTenantId() {
        TenantIdentity id = TenantContext.get();
        if (id == null || id.scope() != TenantScope.TENANT || id.slug() == null) {
            throw new IllegalStateException("a billing member endpoint needs a resolved tenant");
        }
        if (id.tenantId() != null) {
            return id.tenantId();
        }
        return jdbc.queryForObject("SELECT id FROM master.tenants WHERE slug = ?", Long.class, id.slug());
    }

    static int[] paging(Integer page, Integer size) {
        int p = page == null ? 0 : page;
        if (p < 0 || p > MAX_PAGE) {
            throw new PlanValidationException("page", "must be between 0 and " + MAX_PAGE);
        }
        if (size != null && size < 1) {
            throw new PlanValidationException("size", "must be at least 1");
        }
        return new int[]{p, size == null ? 20 : Math.min(size, MAX_SIZE)};
    }

    static String requireType(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }
        if (DocumentModels.Type.parse(type) == null) {
            throw new PlanValidationException("type", "must be INVOICE, RECEIPT or CREDIT_NOTE");
        }
        return type;
    }

    // ------------------------------------------------------------------------------------------ member

    public DocumentModels.Page<PaymentView> payments(Integer page, Integer size) {
        int[] pg = paging(page, size);
        return store.payments(currentTenantId(), pg[0], pg[1]);
    }

    public PaymentView payment(long id) {
        return store.payment(currentTenantId(), id).orElseThrow(() -> new ResourceNotFoundException("Payment not found."));
    }

    public DocumentModels.Page<DocumentView> documents(String type, Integer page, Integer size) {
        int[] pg = paging(page, size);
        String t = requireType(type);
        DocumentModels.Page<Row> rows = store.list(new Filter(currentTenantId(), null, t, null, null, null), pg[0], pg[1]);
        return new DocumentModels.Page<>(rows.items().stream().map(DocumentViews::of).toList(), rows.page(), rows.size(), rows.totalElements(), rows.totalPages());
    }

    public DocumentView document(long id) {
        return DocumentViews.of(store.findOfTenant(currentTenantId(), id).orElseThrow(DocumentService::notFound));
    }

    public Rendered pdf(long id) {
        return render(store.findOfTenant(currentTenantId(), id).orElseThrow(DocumentService::notFound));
    }

    /** Queues the {@code INVOICE_AVAILABLE} e-mail again (the member's own document only). */
    @Transactional
    public void resend(long id) {
        queueResend(store.findOfTenant(currentTenantId(), id).orElseThrow(DocumentService::notFound));
    }

    // ------------------------------------------------------------------------------------------ platform

    public DocumentModels.Page<DocumentView> platformDocuments(String tenant, String type, String number, String from, String to, Integer page, Integer size) {
        int[] pg = paging(page, size);
        Instant f = instant("from", from, false);
        Instant t = instant("to", to, true);
        if (tenant != null && !tenant.isBlank() && !tenant.matches("[a-z0-9-]{1,40}")) {
            throw new PlanValidationException("tenant", "must be a tenant slug");
        }
        if (number != null && number.length() > 80) {
            throw new PlanValidationException("number", "must be at most 80 characters");
        }
        DocumentModels.Page<Row> rows = store.list(new Filter(null, tenant == null || tenant.isBlank() ? null : tenant, requireType(type),
                number == null || number.isBlank() ? null : number.strip(), f, t), pg[0], pg[1]);
        return new DocumentModels.Page<>(rows.items().stream().map(DocumentViews::of).toList(), rows.page(), rows.size(), rows.totalElements(), rows.totalPages());
    }

    public DocumentView platformDocument(long id) {
        return DocumentViews.of(store.find(id).orElseThrow(DocumentService::notFound));
    }

    public Rendered platformPdf(long id) {
        return render(store.find(id).orElseThrow(DocumentService::notFound));
    }

    @Transactional
    public void platformResend(long id) {
        queueResend(store.find(id).orElseThrow(DocumentService::notFound));
    }

    // ------------------------------------------------------------------------------------------ shared

    public record Rendered(byte[] bytes, String number) {
    }

    /** The PDF of a row the caller is allowed to see. */
    public Rendered render(Row row) {
        return new Rendered(renderer.render(DocumentViews.of(row)), row.number());
    }

    private void queueResend(Row row) {
        Map<String, String> vars = new LinkedHashMap<>();
        if (!row.redacted()) {
            DocumentViews.strings(row.member(), DocumentViews.MEMBER_KEYS).entrySet().stream().filter(e -> e.getKey().equals("shopName"))
                    .forEach(e -> vars.put("shopName", e.getValue()));
        }
        vars.put("invoiceNumber", row.number());
        vars.put("documentType", row.type());
        links.origin(row.tenantSlug()).ifPresent(o -> vars.put("billingUrl", o + "/admin/settings/billing"));
        // a resend is a new mail: its own dedupe key (the original mail keeps invoice-available:<id>)
        outbox.enqueue(NotificationKind.INVOICE_AVAILABLE, "invoice-available:" + row.id() + ":resend:" + System.currentTimeMillis() + "-" + RESEND.incrementAndGet(),
                row.tenantId(), vars);
    }

    private static ResourceNotFoundException notFound() {
        return new ResourceNotFoundException("Document not found.");
    }

    /** An ISO instant or a plain date (a date {@code to} includes the whole day); anything else is a 400 field error. */
    static Instant instant(String field, String v, boolean end) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(v.strip());
        } catch (DateTimeParseException ignored) {
            // fall through to a date
        }
        try {
            LocalDate d = LocalDate.parse(v.strip());
            return (end ? d.plusDays(1) : d).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException e) {
            throw new PlanValidationException(field, "must be an ISO date or date-time");
        }
    }

}
