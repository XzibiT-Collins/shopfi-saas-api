package com.example.perfume_budget.notification;

import java.util.List;

public record MailMessage(
        String from,
        String to,
        String subject,
        String html,
        List<MailAttachment> attachments
) {

    public MailMessage {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }

    public MailMessage(String from, String to, String subject, String html) {
        this(from, to, subject, html, List.of());
    }
}
