package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.notification.MailAttachment;
import com.example.perfume_budget.platform.billing.outbox.MailAttachmentProvider;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Attaches the document PDF to the {@code INVOICE_AVAILABLE} e-mail while {@code attachPdfToEmail} is on (default off, O18). The PDF is
 * rendered at SEND time from the immutable row (redaction overlay included), looked up by its unique number AND the tenant of the outbox
 * row, so a mail can never carry another tenant's document.
 */
@Component
public class DocumentMailAttachments implements MailAttachmentProvider {

    private final BillingSettingsService settings;
    private final DocumentStore store;
    private final PdfDocumentRenderer renderer;

    public DocumentMailAttachments(BillingSettingsService settings, DocumentStore store, PdfDocumentRenderer renderer) {
        this.settings = settings;
        this.store = store;
        this.renderer = renderer;
    }

    @Override
    public List<MailAttachment> attachmentsFor(String kind, long tenantId, Map<String, String> variables) {
        String number = variables.get("invoiceNumber");
        if (!"INVOICE_AVAILABLE".equals(kind) || number == null || !settings.current().attachPdfToEmail()) {
            return List.of();
        }
        return store.findByNumber(number).filter(r -> r.tenantId() == tenantId)
                .map(r -> List.of(new MailAttachment(DocumentFileNames.pdfName(r.number()), "application/pdf", renderer.render(DocumentViews.of(r)))))
                .orElse(List.of());
    }
}
