package com.app.notification;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;

import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;

@Slf4j
public class SmtpMailTransport implements MailTransport {
    private final JavaMailSender javaMailSender;
    private final String fromAddress;
    private final String fromName;

    public SmtpMailTransport(JavaMailSender javaMailSender, String fromAddress, String fromName) {
        this.javaMailSender = javaMailSender;
        this.fromAddress = fromAddress;
        this.fromName = fromName;
    }

    @Override
    public void send(MailMessage message) {
        try {
            MimeMessage mimeMessage = javaMailSender.createMimeMessage();
            // EMAIL-01: a text alternative or an attachment needs a multipart message (MIXED_RELATED puts the text/plain +
            // text/html pair in a multipart/alternative, attachments beside it); a bare HTML mail stays single-part
            boolean multipart = message.text() != null || !message.attachments().isEmpty();
            MimeMessageHelper helper = multipart
                    ? new MimeMessageHelper(mimeMessage, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name())
                    : new MimeMessageHelper(mimeMessage, StandardCharsets.UTF_8.name());
            helper.setTo(message.to());
            helper.setSubject(message.subject());
            setFrom(helper, message);
            if (message.text() != null) {
                helper.setText(message.text(), message.html());
            } else {
                helper.setText(message.html(), true);
            }
            for (MailAttachment a : message.attachments()) {
                helper.addAttachment(a.filename(), new org.springframework.core.io.ByteArrayResource(a.content()), a.contentType());
            }
            javaMailSender.send(mimeMessage);
        } catch (MessagingException | UnsupportedEncodingException e) {
            throw new MailDeliveryException("Failed to send email via SMTP", e);
        }
    }

    /**
     * BRAND-02: the message's own display name (a store's) wins over the configured one. {@link InternetAddress} quotes
     * the name when it holds specials (comma, quote, {@code <}) and encodes non-ASCII; control characters are removed
     * first.
     */
    private void setFrom(MimeMessageHelper helper, MailMessage message) throws MessagingException, UnsupportedEncodingException {
        String name = SenderNames.clean(message.fromName() != null ? message.fromName() : fromName);
        if (name == null) {
            helper.setFrom(fromAddress);
            return;
        }
        helper.setFrom(new InternetAddress(fromAddress, name, StandardCharsets.UTF_8.name()));
    }
}
