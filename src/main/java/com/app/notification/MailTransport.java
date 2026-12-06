package com.app.notification;

public interface MailTransport {
    void send(MailMessage message);
}
