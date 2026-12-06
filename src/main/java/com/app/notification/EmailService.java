package com.app.notification;

import com.app.events.OrderStatusChangeEvent;
import com.app.model.Order;
import com.app.model.Payment;

public interface EmailService {
    /** EVT-01b: throws {@link MailNotSentException} when not sent (the side-effect outbox retries it); same below. */
    void sendCustomerReceipt(Payment payment);
    void sendAdminOrderNotification(Payment payment);
    void notifyAdminOnSuccessfulOrderCreation(Order order);
    /** Sends the reset link for the tenant identified by {@code tenantSlug} (its own storefront origin). */
    void sendForgotPasswordEmail(String recipientEmail, String recipientName, String token, String tenantSlug);
    void sendOtpEmail(String email, String otp);
    /** API-RD-04: mails a store OWNER the sign-in link of their store (links are built from the registry, never from input). */
    void sendStoreLoginLinkEmail(String ownerEmail, String storeName, String tenantSlug);
    void notifyCustomerOnOrderStatusChange(OrderStatusChangeEvent event);
}
