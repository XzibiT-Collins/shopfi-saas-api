package com.app.notification;

import com.app.config.brand.BrandProperties;
import com.app.events.OrderStatusChangeEvent;
import com.app.model.DeliveryDetail;
import com.app.model.Order;
import com.app.model.Payment;
import com.app.model.User;
import com.app.repository.DeliveryDetailRepository;
import com.app.tenancy.TenantLinkBuilder;
import com.app.platform.service.OnboardingProperties;
import com.app.service.OtpServiceImpl;
import com.app.tenancy.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

@Slf4j
@Component
public class EmailServiceImpl implements EmailService{
    private final MailTransport mailTransport;
    private final TemplateEngine templateEngine;
    private final DeliveryDetailRepository deliveryDetailRepository;
    private final String adminEmail;
    private final TenantLinkBuilder tenantLinkBuilder;
    private final String appName;
    private final StoreNameResolver storeNames;
    /** EMAIL-01: the owner signup code's validity (onboarding.otp-valid-minutes), stated in its e-mail. */
    private final int ownerOtpValidMinutes;

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm", Locale.ENGLISH);

    public EmailServiceImpl(
            MailTransport mailTransport,
            TemplateEngine templateEngine,
            DeliveryDetailRepository deliveryDetailRepository,
            String adminEmail,
            TenantLinkBuilder tenantLinkBuilder,
            BrandProperties brand,
            StoreNameResolver storeNames
    ) {
        this(mailTransport, templateEngine, deliveryDetailRepository, adminEmail, tenantLinkBuilder, brand, storeNames,
                new OnboardingProperties());
    }

    @Autowired
    public EmailServiceImpl(
            MailTransport mailTransport,
            TemplateEngine templateEngine,
            DeliveryDetailRepository deliveryDetailRepository,
            @Value("${app.admin.email}") String adminEmail,
            TenantLinkBuilder tenantLinkBuilder,
            BrandProperties brand,
            StoreNameResolver storeNames,
            OnboardingProperties onboarding
    ) {
        this.mailTransport = mailTransport;
        this.templateEngine = templateEngine;
        this.deliveryDetailRepository = deliveryDetailRepository;
        this.adminEmail = adminEmail;
        this.tenantLinkBuilder = tenantLinkBuilder;
        this.appName = brand.name();
        this.storeNames = storeNames;
        this.ownerOtpValidMinutes = onboarding.getOtpValidMinutes();
    }

    @Override
    public void sendCustomerReceipt(Payment payment) {
        try{
            Order order = payment.getOrder();
            User user = getUserFromOrder(order);
            DeliveryDetail deliveryAddress = deliveryDetailRepository.findByUserAndIsDefaultTrue(user).orElse(null);
            // EVT-01c (5): a receipt needs the default address; without one it fails the same way every time (not retried)
            java.util.Objects.requireNonNull(deliveryAddress, "default delivery address");
            // the outbox worker runs with the row's tenant bound (it read the payment from that tenant's schema)
            String slug = TenantContext.getSlug();
            String storeName = storeNames.forCurrentTenant();
            Context context = storeContext(storeName, slug);
            String subject = "Your Order Receipt - " + order.getOrderNumber();
            context.setVariable("recipientName", blankToNull(user.getFullName()));
            context.setVariable("order", order);
            context.setVariable("payment", payment);
            context.setVariable("phone", blankToNull(deliveryAddress.getPhoneNumber()));
            context.setVariable("address", blankToNull(deliveryAddress.getAddressLine1()));
            context.setVariable("city", blankToNull(deliveryAddress.getCity()));
            context.setVariable("orderUrl", link(slug, "/account/orders/" + encode(order.getOrderNumber())));
            context.setVariable("lead", greeting(user.getFullName()) + "we’ve received your payment for order #"
                    + order.getOrderNumber() + ". Here’s your receipt.");
            context.setVariable("paidLine", paidLine(order, payment));
            page(context, subject, "Receipt", "Thank you for your order #" + order.getOrderNumber() + ". Total paid: "
                    + order.getTotalAmount() + ".");
            send("order-receipt", context, user.getEmail(), subject, storeName);
        }catch (Exception e){
            throw lost("Customer receipt", payment, e);
        }
    }

    @Override
    public void sendAdminOrderNotification(Payment payment) {
        try{
            Order order = payment.getOrder();
            Context context = platformContext();
            context.setVariable("order", order);
            context.setVariable("payment", payment);
            String subject = "Payment successful for order #" + order.getOrderNumber() + ": Awaiting Processing and Delivery";
            context.setVariable("adminOrderUrl", adminOrderLink(order));
            context.setVariable("paidLine", paidLine(order, payment));
            page(context, subject, "New payment", "Order #" + order.getOrderNumber() + " is paid (" + order.getTotalAmount()
                    + ") and ready to be packed.");
            send("success-payment", context, adminEmail, subject, null);
        }catch (Exception e){
            throw lost("Admin payment e-mail", payment, e);
        }
    }

    @Override
    public void notifyAdminOnSuccessfulOrderCreation(Order order) {
        try{
            Context context = platformContext();
            context.setVariable("order", order);
            String subject = "New Order Received - " + order.getOrderNumber() + ": Awaiting payment from customer";
            context.setVariable("adminOrderUrl", adminOrderLink(order));
            context.setVariable("placedLine", order.getCreatedAt() == null ? null : "Placed on " + WHEN.format(order.getCreatedAt()));
            page(context, subject, "New order", "Order #" + order.getOrderNumber() + " (" + order.getTotalAmount()
                    + ") is waiting for the customer’s payment.");
            send("success-order", context, adminEmail, subject, null);
            log.info("Admin notified of new order: {}", order.getOrderNumber());
        }catch (Exception e){
            throw new MailNotSentException("Admin new-order e-mail", "order " + (order == null ? null : order.getOrderNumber()), e);
        }
    }

    @Override
    public void sendForgotPasswordEmail(String recipientEmail, String recipientName, String token, String tenantSlug) {
        try{
            String storeName = storeNames.forTenant(tenantSlug);
            Context context = storeContext(storeName, tenantSlug);
            String resetPasswordUrl = tenantLinkBuilder.resetPasswordLink(tenantSlug, token);
            context.setVariable("recipientName", recipientName);
            context.setVariable("resetPasswordLink", resetPasswordUrl);
            context.setVariable("validMinutes", OtpServiceImpl.RESET_PASSWORD_TOKEN_EXPIRATION_MINUTES);
            context.setVariable("lead", greeting(recipientName) + "we received a request to reset the password for your "
                    + storeName + " account. Use the button below to choose a new one.");
            String subject = "Reset your " + storeName + " password";
            page(context, subject, "Account security", "Use this link within " + OtpServiceImpl.RESET_PASSWORD_TOKEN_EXPIRATION_MINUTES
                    + " minutes to choose a new password.");
            send("forgot-password", context, recipientEmail, subject, storeName);
            log.info("Password reset e-mail sent (tenant {})", tenantSlug);
        }catch (Exception e){
            logLost("Password reset e-mail", "tenant " + tenantSlug, e);
        }
    }

    @Override
    public void sendStoreLoginLinkEmail(String ownerEmail, String storeName, String tenantSlug) {
        try{
            String name = StoreNameResolver.orSlug(storeName, tenantSlug);
            Context context = storeContext(name, tenantSlug);
            context.setVariable("loginLink", tenantLinkBuilder.adminLoginLink(tenantSlug)
                    .orElseThrow(() -> new IllegalStateException("No tenant origin for tenant " + tenantSlug)));
            String subject = "Your store sign-in link";
            page(context, subject, "Store sign-in", "Here is the sign-in page of " + name + ".");
            send("store-login-link", context, ownerEmail, subject, name);
            log.info("Store sign-in link e-mail sent (tenant {})", tenantSlug);
        }catch (Exception e){
            logLost("Store sign-in link e-mail", "tenant " + tenantSlug, e);
        }
    }

    @Override
    public void sendOtpEmail(String recipientEmail, String otpCode, String tenantSlug, OtpPurpose purpose) {
        try{
            String storeName = storeNames.forTenant(tenantSlug);
            Context context = storeContext(storeName, tenantSlug);
            boolean signIn = purpose == OtpPurpose.SIGN_IN;
            String subject = otpSubject(otpCode, storeName, purpose);
            otpPage(context, subject, otpCode, OtpServiceImpl.LOGIN_OTP_EXPIRATION_MINUTES, signIn ? OtpPurpose.SIGN_IN.name() : OtpPurpose.VERIFY_EMAIL.name());
            context.setVariable("headline", signIn ? "Here’s your sign-in code." : "Let’s make sure it’s you.");
            context.setVariable("lead", signIn
                    ? "Enter this code to finish signing in to your " + storeName + " account."
                    : "Enter this code to verify your email address and finish creating your " + storeName + " account.");
            context.setVariable("codeLabel", signIn ? "Your sign-in code" : "Your verification code");
            context.setVariable("ignoreNote", signIn
                    ? "Didn’t try to sign in? You can ignore this email, and consider changing your password."
                    : "Didn’t request this? You can safely ignore this email. No account is created without the code.");
            send("verify-otp", context, recipientEmail, subject, storeName);
            log.info("OTP e-mail sent (tenant {})", tenantSlug);
        }catch (Exception e){
            logLost("OTP e-mail", "tenant " + tenantSlug, e);
        }
    }

    @Override
    public void sendOwnerSignupOtpEmail(String recipientEmail, String otpCode) {
        try{
            Context context = platformContext();
            String subject = otpSubject(otpCode, appName, OtpPurpose.VERIFY_EMAIL);
            otpPage(context, subject, otpCode, ownerOtpValidMinutes, "OWNER_SIGNUP");
            context.setVariable("headline", "Let’s make sure it’s you.");
            context.setVariable("lead", "Enter this code to verify your email address and continue setting up your store on "
                    + appName + ".");
            context.setVariable("codeLabel", "Your verification code");
            context.setVariable("ignoreNote", "Didn’t request this? You can safely ignore this email. No store is created without the code.");
            send("verify-otp", context, recipientEmail, subject, null);
            log.info("Signup OTP e-mail sent");
        }catch (Exception e){
            logLost("Signup OTP e-mail", "a signup", e);
        }
    }

    @Override
    public void notifyCustomerOnOrderStatusChange(OrderStatusChangeEvent event) {
        try{
            String storeName = storeNames.forTenant(event.tenantSlug());
            Context context = storeContext(storeName, event.tenantSlug());
            OrderStatusCopy copy = OrderStatusCopy.of(event.status(), event.orderNumber(), storeName);
            context.setVariable("orderNumber", event.orderNumber());
            context.setVariable("orderStatus", event.status());
            context.setVariable("glyph", copy.glyph());
            context.setVariable("headline", copy.headline());
            context.setVariable("lead", copy.lead());
            context.setVariable("statusLabel", copy.statusLabel());
            context.setVariable("steps", copy.steps());
            context.setVariable("progressText", copy.progressText());
            context.setVariable("orderUrl", link(event.tenantSlug(), "/account/orders/" + encode(event.orderNumber())));
            page(context, copy.subject(), copy.eyebrow(), copy.headline() + " " + copy.lead());
            send("order-status-update", context, event.customerEmail(), copy.subject(), storeName);
            log.info("Order status e-mail sent for order {}", event.orderNumber());
        }catch (Exception e){
            logLost("Order status e-mail", "order " + event.orderNumber(), e);
        }
    }

    /**
     * EMAIL-01: the subject of a code e-mail STARTS with the code ("482916 is your Acme verification code"), so mail
     * clients offer it (Gmail's copy-code chip, Apple Mail / Safari one-time-code AutoFill look for "code" and the digits).
     */
    static String otpSubject(String code, String brand, OtpPurpose purpose) {
        return code + " is your " + brand + (purpose == OtpPurpose.SIGN_IN ? " sign-in code" : " verification code");
    }

    private static void otpPage(Context context, String subject, String code, long validMinutes, String purpose) {
        context.setVariable("otpCode", code);
        context.setVariable("validMinutes", validMinutes);
        context.setVariable("purpose", purpose);
        page(context, subject, "Account security", code + " is your " + ("SIGN_IN".equals(purpose) ? "sign-in" : "verification")
                + " code. It is valid for " + validMinutes + " minutes.");
    }

    // HELPER METHODS

    /**
     * BRAND-02: every template names its sender from {@code brandName}, never a hard-coded name. A platform or
     * owner-facing e-mail is branded with APP_NAME (BRAND-01).
     */
    private Context platformContext() {
        Context context = new Context();
        context.setVariable("brandName", appName);
        return context;
    }

    /**
     * BRAND-02: an e-mail to a store's customers is branded with the store's name, never APP_NAME. EMAIL-01: its footer
     * links to the store (its own origin) when that is known.
     */
    private Context storeContext(String storeName, String slug) {
        Context context = new Context();
        context.setVariable("brandName", storeName);
        context.setVariable("storeName", storeName);
        String home = link(slug, "");
        if (home != null) {
            context.setVariable("helpUrl", home);
            context.setVariable("helpLabel", "Visit " + storeName);
        }
        return context;
    }

    /** EMAIL-01: the title (the subject), the eyebrow over the card and the inbox preview line. */
    private static void page(Context context, String subject, String eyebrow, String preheader) {
        context.setVariable("subjectLine", subject);
        context.setVariable("eyebrow", eyebrow);
        context.setVariable("preheader", preheader);
    }

    /** The store's own origin + {@code path}, or null when the store has no resolvable origin (the button is left out). */
    private String link(String slug, String path) {
        if (slug == null || slug.isBlank() || TenantContext.PLATFORM_SLUG.equals(slug)) {
            return null;
        }
        try {
            return tenantLinkBuilder.origin(slug).map(o -> o + path).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The admin order page of the store the outbox worker is bound to (the admin mails run there), or null. */
    private String adminOrderLink(Order order) {
        return order == null || order.getOrderNumber() == null ? null
                : link(TenantContext.getSlug(), "/admin/orders/" + encode(order.getOrderNumber()));
    }

    private static String paidLine(Order order, Payment payment) {
        StringBuilder b = new StringBuilder("Order #").append(order.getOrderNumber());
        if (payment.getPaidAt() != null) {
            b.append(" \u00b7 Paid on ").append(WHEN.format(payment.getPaidAt()));
        }
        if (payment.getSystemReference() != null) {
            b.append(" \u00b7 Ref ").append(payment.getSystemReference());
        }
        return b.toString();
    }

    /** A store name or order number is data: no control character may reach the Subject header. */
    static String cleanSubject(String s) {
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().filter(c -> !Character.isISOControl(c) && c != 0x2028 && c != 0x2029).forEach(b::appendCodePoint);
        return b.toString();
    }

    private static String greeting(String name) {
        String n = blankToNull(name);
        return n == null ? "" : "Hi " + n + ", ";
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static String encode(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    /**
     * EVT-01b (L2): the receipt, admin payment and admin new-order e-mails run from the side-effect outbox, so they
     * THROW {@link MailNotSentException} (reference + exception class, no cause) and the outbox logs and retries.
     * EVT-01: a receipt / order e-mail that was not sent is logged with the order / payment reference (so it can be
     * re-sent), never with the recipient's address or the exception text (a transport error can quote it). Rework 1
     * (F3): the stack trace is no longer logged at all (its messages can carry the address); OTP / reset e-mails log
     * no address either, only the tenant.
     */
    private static MailNotSentException lost(String what, Payment payment, Exception e) {
        Order order = payment == null ? null : payment.getOrder();
        return new MailNotSentException(what, "order " + (order == null ? null : order.getOrderNumber()) + ", payment "
                + (payment == null ? null : payment.getId()) + " (ref "
                + (payment == null ? null : payment.getProviderPaymentReference()) + ")", e);
    }

    private static void logLost(String what, String reference, Exception e) {
        log.error("{} for {} was NOT sent: {}", what, reference, e.getClass().getName());
    }

    /**
     * Renders {@code template} and sends it with its plain-text alternative (EMAIL-01). {@code storeName} null: a platform /
     * owner-facing e-mail under the transport's configured sender name (APP_NAME by default); otherwise (BRAND-02) a store
     * e-mail under the store's name (the From address stays the configured one).
     */
    private void send(String template, Context context, String recipientEmail, String subject, String storeName) {
        String html = templateEngine.process(template, context);
        mailTransport.send(new MailMessage(adminEmail, recipientEmail, cleanSubject(subject), html, List.of(), storeName,
                PlainText.fromHtml(html)));
    }

    private User getUserFromOrder(Order order) {
        return order != null ? order.getUser() : null;
    }
}
