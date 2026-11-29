package com.example.perfume_budget.platform.billing.outbox;

import com.example.perfume_budget.notification.MailAttachment;

import java.util.List;
import java.util.Map;

/**
 * Supplies the files attached to a billing e-mail when the outbox drainer sends it (BILL-05: the document PDF of an
 * {@code INVOICE_AVAILABLE} mail while {@code attachPdfToEmail} is on). The outbox payload never holds bytes; the provider
 * looks the file up at send time from the immutable row.
 */
public interface MailAttachmentProvider {

    /** Never null. Must return nothing for a document that does not belong to {@code tenantId}. */
    List<MailAttachment> attachmentsFor(String kind, long tenantId, Map<String, String> variables);
}
