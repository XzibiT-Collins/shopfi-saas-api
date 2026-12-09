package com.app.notification;

import com.app.events.OrderStatusChangeEvent;
import com.app.model.Order;
import com.app.model.Payment;

/**
 * BRAND-02: e-mails to a store's customers (and its own staff on the store's sign-in pages) carry the STORE's name
 * (header, footer, wording and the From display name; {@link StoreNameResolver}); platform and owner-facing e-mails
 * (the deployment's admin notifications, owner signup) carry APP_NAME.
 */
public interface EmailService {
    /** EVT-01b: throws {@link MailNotSentException} when not sent (the side-effect outbox retries it); same below. */
    void sendCustomerReceipt(Payment payment);
    void sendAdminOrderNotification(Payment payment);
    void notifyAdminOnSuccessfulOrderCreation(Order order);
    /** Sends the reset link for the tenant identified by {@code tenantSlug} (its own storefront origin). */
    void sendForgotPasswordEmail(String recipientEmail, String recipientName, String token, String tenantSlug);
    /**
     * A store's registration / login code, branded with the store of {@code tenantSlug}. EMAIL-01: {@code purpose} picks
     * the wording and subject ("482916 is your Acme verification code" / "... sign-in code").
     */
    void sendOtpEmail(String email, String otp, String tenantSlug, OtpPurpose purpose);
    /** BRAND-02: the onboarding code of a new store owner, a platform e-mail (APP_NAME). */
    void sendOwnerSignupOtpEmail(String email, String otp);
    /** API-RD-04: mails a store OWNER the sign-in link of their store (links are built from the registry, never from input). */
    void sendStoreLoginLinkEmail(String ownerEmail, String storeName, String tenantSlug);
    void notifyCustomerOnOrderStatusChange(OrderStatusChangeEvent event);
}
