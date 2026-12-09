package com.app.notification;

import java.util.List;

/**
 * One e-mail. {@code fromName} (BRAND-02) is the display name of the From header for this message only, e.g. the
 * store's name on a mail to its customers; {@code null} keeps the transport's configured name
 * ({@code notification.email.from-name}, APP_NAME by default). The From address is always the configured one.
 */
public record MailMessage(
        String from,
        String to,
        String subject,
        String html,
        List<MailAttachment> attachments,
        String fromName
) {

    public MailMessage {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }

    public MailMessage(String from, String to, String subject, String html, List<MailAttachment> attachments) {
        this(from, to, subject, html, attachments, null);
    }

    public MailMessage(String from, String to, String subject, String html) {
        this(from, to, subject, html, List.of(), null);
    }
}
