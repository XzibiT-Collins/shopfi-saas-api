package com.app.notification;

import java.util.List;

/**
 * One e-mail. {@code fromName} (BRAND-02) is the display name of the From header for this message only, e.g. the
 * store's name on a mail to its customers; {@code null} keeps the transport's configured name
 * ({@code notification.email.from-name}, APP_NAME by default). The From address is always the configured one.
 *
 * <p>EMAIL-01: {@code text} is the optional plain-text alternative of {@code html}; when set, both transports send the
 * message as {@code multipart/alternative} (text first, HTML preferred), so a client that cannot show HTML (or a code
 * picker reading the text part) gets the same content.
 */
public record MailMessage(
        String from,
        String to,
        String subject,
        String html,
        List<MailAttachment> attachments,
        String fromName,
        String text
) {

    public MailMessage {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        text = text == null || text.isBlank() ? null : text;
    }

    public MailMessage(String from, String to, String subject, String html, List<MailAttachment> attachments, String fromName) {
        this(from, to, subject, html, attachments, fromName, null);
    }

    public MailMessage(String from, String to, String subject, String html, List<MailAttachment> attachments) {
        this(from, to, subject, html, attachments, null, null);
    }

    public MailMessage(String from, String to, String subject, String html) {
        this(from, to, subject, html, List.of(), null, null);
    }

    /** The same message with {@code text} as its plain-text alternative. */
    public MailMessage withText(String text) {
        return new MailMessage(from, to, subject, html, attachments, fromName, text);
    }
}
