package com.app.notification;

import com.app.config.brand.BrandProperties;
import com.app.enums.CurrencyCode;
import com.app.enums.OrderProcessingStatus;
import com.app.events.OrderStatusChangeEvent;
import com.app.model.DeliveryDetail;
import com.app.model.Money;
import com.app.model.Order;
import com.app.model.OrderItem;
import com.app.model.Payment;
import com.app.model.User;
import com.app.platform.billing.NotificationKind;
import com.app.platform.billing.outbox.BillingMailService;
import com.app.platform.service.OnboardingProperties;
import com.app.repository.DeliveryDetailRepository;
import com.app.support.TestLinkBuilders;
import com.app.support.TestStoreNames;
import com.app.tenancy.TenantContext;
import com.app.tenancy.TenantIdentity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * EMAIL-01: sample data for every e-mail, rendered with the REAL templates and engine (EmailDesignTest, and the preview
 * files of {@link EmailPreviewWriterTest}). Neutral names only (BRAND-01): the app is "Platformname Test", the store
 * "Acme Outfitters" (slug acme, origin https://acme.example.test).
 */
final class EmailSamples {

    static final String APP = "Platformname Test";
    static final String SLUG = "acme";
    static final String STORE = "Acme Outfitters";
    static final String CODE = "482916";
    static final String ORIGIN = "https://acme.example.test";

    private EmailSamples() {
    }

    /** One sample e-mail: a name for the preview file and how to send it. */
    record Sample(String name, Consumer<EmailServiceImpl> send) {
    }

    static EmailServiceImpl service(List<MailMessage> sent) {
        return service(sent, new OnboardingProperties());
    }

    static EmailServiceImpl service(List<MailMessage> sent, OnboardingProperties onboarding) {
        DeliveryDetailRepository addresses = mock(DeliveryDetailRepository.class);
        DeliveryDetail address = new DeliveryDetail();
        address.setPhoneNumber("024 000 0000");
        address.setAddressLine1("12 Independence Avenue");
        address.setCity("Accra");
        when(addresses.findByUserAndIsDefaultTrue(any())).thenReturn(Optional.of(address));
        return new EmailServiceImpl(sent::add, EmailTemplatesBrandTest.engine(), addresses, "admin@shop.test",
                TestLinkBuilders.linkBuilder("example.test", "https://frontend.example.com/reset-password"),
                new BrandProperties(APP), TestStoreNames.resolver(Map.of(SLUG, STORE)), onboarding);
    }

    static BillingMailService billing(List<MailMessage> sent) {
        return new BillingMailService(sent::add, EmailTemplatesBrandTest.engine(), "billing@shop.test", new BrandProperties(APP));
    }

    /** The receipt and the admin mails run on the outbox worker, bound to the order's tenant. */
    static void boundToStore() {
        TenantContext.set(TenantIdentity.tenant(SLUG, "tenant_" + SLUG));
    }

    static Payment payment() {
        User u = new User();
        u.setEmail("ama@buyer.test");
        u.setFullName("Ama Mensah");
        Order o = new Order();
        o.setId(1L);
        o.setOrderNumber("PB-20261209-K7Q2M");
        o.setUser(u);
        List<OrderItem> items = new ArrayList<>();
        items.add(item(o, "Ceramic cup, oat", 2, "24.00"));
        items.add(item(o, "Linen napkins (set of 4)", 1, "35.50"));
        o.setItems(items);
        o.setSubtotal(ghs("83.50"));
        o.setDiscountAmount(ghs("8.35"));
        o.setTotalTaxAmount(ghs("3.84"));
        o.setTotalAmount(ghs("78.99"));
        o.setCreatedAt(LocalDateTime.of(2026, 12, 9, 10, 0));
        Payment p = new Payment();
        p.setId(1L);
        p.setSystemReference("PAY-7F3K9");
        p.setProviderPaymentReference("T685204417");
        p.setCustomerEmail("ama@buyer.test");
        p.setPaidAt(LocalDateTime.of(2026, 12, 9, 10, 5));
        p.setOrder(o);
        return p;
    }

    private static OrderItem item(Order o, String name, int qty, String unit) {
        OrderItem i = new OrderItem();
        i.setOrder(o);
        i.setProductName(name);
        i.setQuantity(qty);
        i.setUnitPrice(ghs(unit));
        i.setTotalPrice(ghs(new BigDecimal(unit).multiply(BigDecimal.valueOf(qty)).toPlainString()));
        return i;
    }

    private static Money ghs(String amount) {
        return new Money(new BigDecimal(amount), CurrencyCode.GHS);
    }

    static OrderStatusChangeEvent status(OrderProcessingStatus s) {
        return new OrderStatusChangeEvent("PB-20261209-K7Q2M", "ama@buyer.test", s, SLUG);
    }

    /** Every EmailService e-mail, one sample each (every order status, both code purposes). */
    static List<Sample> serviceSamples() {
        List<Sample> out = new ArrayList<>();
        out.add(new Sample("order-receipt", s -> {
            boundToStore();
            s.sendCustomerReceipt(payment());
        }));
        out.add(new Sample("admin-payment-received", s -> {
            boundToStore();
            s.sendAdminOrderNotification(payment());
        }));
        out.add(new Sample("admin-new-order", s -> {
            boundToStore();
            s.notifyAdminOnSuccessfulOrderCreation(payment().getOrder());
        }));
        out.add(new Sample("password-reset", s -> s.sendForgotPasswordEmail("ama@buyer.test", "Ama Mensah", "tok123", SLUG)));
        out.add(new Sample("store-sign-in-link", s -> s.sendStoreLoginLinkEmail("owner@shop.test", STORE, SLUG)));
        out.add(new Sample("code-verify-email", s -> s.sendOtpEmail("ama@buyer.test", CODE, SLUG, OtpPurpose.VERIFY_EMAIL)));
        out.add(new Sample("code-sign-in", s -> s.sendOtpEmail("ama@buyer.test", CODE, SLUG, OtpPurpose.SIGN_IN)));
        out.add(new Sample("code-owner-signup", s -> s.sendOwnerSignupOtpEmail("owner@shop.test", CODE)));
        for (OrderProcessingStatus st : OrderProcessingStatus.values()) {
            out.add(new Sample("order-status-" + st.name().toLowerCase().replace('_', '-'), s -> s.notifyCustomerOnOrderStatusChange(status(st))));
        }
        return out;
    }

    /** One billing sample: the kind and the variables its producer really writes (see the outbox.enqueue callers). */
    record BillingSample(String name, String kind, Map<String, String> vars) {
    }

    static List<BillingSample> billingSamples() {
        String url = ORIGIN + "/admin/settings/billing";
        List<BillingSample> out = new ArrayList<>();
        out.add(b("TRIAL_REMINDER", "shopName", STORE, "planName", "Growth", "trialEndsAt", "2026-12-12T09:00:00Z", "daysLeft", "3",
                "amount", "199.00", "cardLast4", "4081", "billingUrl", url));
        out.add(b("TRIAL_ENDS_TODAY", "shopName", STORE, "planName", "Growth", "trialEndsAt", "2026-12-09T18:00:00Z", "daysLeft", "0",
                "amount", "199.00", "billingUrl", url));
        out.add(b("TRIAL_ENDED", "shopName", STORE, "trialEndsAt", "2026-12-09T18:00:00Z", "billingUrl", url));
        out.add(b("PAYMENT_SUCCEEDED", "shopName", STORE, "amount", "199.00", "planName", "Growth", "billingUrl", url));
        out.add(b("PAYMENT_FAILED", "shopName", STORE, "amount", "199.00", "graceEndsAt", "2026-12-16T09:00:00Z",
                "nextRetryAt", "2026-12-11T09:00:00Z", "cardLast4", "4081", "billingUrl", url));
        out.add(new BillingSample("PAYMENT_FAILED-under-review", "PAYMENT_FAILED",
                vars("shopName", STORE, "amount", "199.00", "underReview", "true", "billingUrl", url)));
        out.add(b("RETRY_SCHEDULED", "shopName", STORE, "amount", "199.00", "graceEndsAt", "2026-12-16T09:00:00Z",
                "nextRetryAt", "2026-12-13T09:00:00Z", "cardLast4", "4081", "billingUrl", url));
        out.add(b("GRACE_STARTED", "shopName", STORE, "graceEndsAt", "2026-12-16T09:00:00Z", "billingUrl", url));
        out.add(b("GRACE_REMINDER", "shopName", STORE, "amount", "199.00", "graceEndsAt", "2026-12-16T09:00:00Z",
                "nextRetryAt", "2026-12-13T09:00:00Z", "billingUrl", url));
        out.add(b("GRACE_ENDING", "shopName", STORE, "amount", "199.00", "graceEndsAt", "2026-12-16T09:00:00Z", "billingUrl", url));
        out.add(b("ACCESS_RESTRICTED", "shopName", STORE, "amount", "199.00", "cardLast4", "4081", "billingUrl", url));
        out.add(b("ACCESS_RESTORED", "shopName", STORE, "amount", "199.00", "planName", "Growth", "billingUrl", url));
        out.add(b("RENEWAL_REMINDER", "shopName", STORE, "billingUrl", url));
        out.add(b("UPGRADE_APPLIED", "shopName", STORE, "planName", "Scale", "amount", "120.00", "billingUrl", url));
        out.add(b("DOWNGRADE_SCHEDULED", "shopName", STORE, "planName", "Starter", "interval", "MONTHLY",
                "effectiveAt", "2027-01-09T00:00:00Z", "billingUrl", url));
        out.add(b("DOWNGRADE_APPLIED", "shopName", STORE, "planName", "Starter", "interval", "MONTHLY", "amount", "99.00", "billingUrl", url));
        out.add(b("CANCELLATION_SCHEDULED", "shopName", STORE, "effectiveAt", "2027-01-09T00:00:00Z", "billingUrl", url));
        out.add(b("CANCELLATION_REVERSED", "shopName", STORE, "planName", "Growth", "billingUrl", url));
        out.add(b("SUBSCRIPTION_ENDED", "shopName", STORE, "effectiveAt", "2026-12-09T00:00:00Z", "billingUrl", url));
        out.add(b("INVOICE_AVAILABLE", "shopName", STORE, "invoiceNumber", "SUB-2026-000042", "documentType", "INVOICE", "billingUrl", url));
        out.add(b("REFUND_ISSUED", "shopName", STORE, "amount", "199.00", "invoiceNumber", "SUB-2026-000042", "billingUrl", url));
        out.add(b("PRICE_CHANGE_NOTICE", "shopName", STORE, "planName", "Growth", "oldAmount", "199.00", "newAmount", "229.00",
                "effectiveAt", "2027-01-09T00:00:00Z", "billingUrl", url));
        out.add(b("COMPLIMENTARY_STARTED", "shopName", STORE, "planName", "Scale", "effectiveAt", "2027-03-31T00:00:00Z", "billingUrl", url));
        out.add(b("COMPLIMENTARY_ENDING", "shopName", STORE, "effectiveAt", "2027-03-31T00:00:00Z", "billingUrl", url));
        out.add(b("COMPLIMENTARY_ENDED", "shopName", STORE, "planName", "Scale", "billingUrl", url));
        out.add(b("CARD_EXPIRING", "shopName", STORE, "cardBrand", "visa", "cardLast4", "4081", "cardExpiry", "12/2026", "billingUrl", url));
        out.add(b("CARD_UPDATED", "shopName", STORE, "cardBrand", "mastercard", "cardLast4", "5521", "billingUrl", url));
        out.add(b("FIRST_PAYMENT_REQUIRED", "shopName", STORE, "planName", "Growth", "amount", "199.00", "cardLast4", "4081",
                "reason", "TRIAL_ALREADY_USED", "billingUrl", url));
        out.add(new BillingSample("FIRST_PAYMENT_REQUIRED-plan-changed", "FIRST_PAYMENT_REQUIRED", vars("shopName", STORE, "planName", "Growth",
                "amount", "199.00", "reason", "PLAN_CHANGED_TO_PAID", "billingUrl", url)));
        out.add(b("TRIAL_NOT_GRANTED", "shopName", STORE, "planName", "Growth", "billingUrl", url));
        return out;
    }

    /** Every NotificationKind has at least one sample (and TRIAL_NOT_GRANTED, the retired kind old rows may still carry). */
    static boolean coversEveryKind() {
        List<String> kinds = billingSamples().stream().map(BillingSample::kind).toList();
        for (NotificationKind k : NotificationKind.values()) {
            if (!kinds.contains(k.name())) {
                return false;
            }
        }
        return true;
    }

    private static BillingSample b(String kind, String... kv) {
        return new BillingSample(kind, kind, vars(kv));
    }

    private static Map<String, String> vars(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }
}
