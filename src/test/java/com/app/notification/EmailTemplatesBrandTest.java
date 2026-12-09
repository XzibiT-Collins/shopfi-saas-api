package com.app.notification;

import com.app.config.brand.BrandProperties;
import com.app.enums.CurrencyCode;
import com.app.enums.OrderProcessingStatus;
import com.app.events.OrderStatusChangeEvent;
import com.app.model.DeliveryDetail;
import com.app.model.Money;
import com.app.model.Order;
import com.app.model.Payment;
import com.app.model.User;
import com.app.platform.billing.outbox.BillingMailService;
import com.app.repository.DeliveryDetailRepository;
import com.app.support.TestLinkBuilders;
import com.app.support.TestStoreNames;
import com.app.tenancy.TenantContext;
import com.app.tenancy.TenantIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * BRAND-01 / BRAND-02, rendered with the REAL templates and engine: an e-mail to a store's customers carries the STORE's
 * registered name (header, footer, wording, From display name) and never APP_NAME; a platform / owner-facing e-mail
 * carries APP_NAME. The retired product names are caught repository-wide by BrandGuardTest.
 */
class EmailTemplatesBrandTest {

    private static final String APP = "Platformname Test";
    private static final String SLUG = "acme"; // known to TestLinkBuilders (the sign-in link needs its origin)
    private static final String STORE = "Acme Outfitters";
    private static final Pattern BRAND_MARKER = Pattern.compile("data-brand=\"(?:header|footer)\"[^>]*>([^<]*)<");

    private final List<MailMessage> sent = new ArrayList<>();

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    static TemplateEngine engine() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        return engine;
    }

    private EmailServiceImpl service(String appName, Map<String, String> storesBySlug) {
        DeliveryDetailRepository addresses = mock(DeliveryDetailRepository.class);
        DeliveryDetail address = new DeliveryDetail();
        address.setPhoneNumber("0240000000");
        address.setAddressLine1("1 Main Road");
        address.setCity("Accra");
        when(addresses.findByUserAndIsDefaultTrue(any())).thenReturn(Optional.of(address));
        return new EmailServiceImpl(sent::add, engine(), addresses, "admin@shop.test",
                TestLinkBuilders.linkBuilder("example.test", "https://frontend.example.com/reset-password"),
                new BrandProperties(appName), TestStoreNames.resolver(storesBySlug));
    }

    private EmailServiceImpl service() {
        return service(APP, Map.of(SLUG, STORE));
    }

    private MailMessage send(EmailServiceImpl service, Consumer<EmailServiceImpl> kind) {
        int before = sent.size();
        kind.accept(service);
        assertThat(sent).as("one mail sent").hasSize(before + 1);
        return sent.get(before);
    }

    /** The receipt runs on the outbox worker, which has the row's tenant bound (here without its name: read from the registry). */
    private static void outboxWorkerOf(String slug) {
        TenantContext.set(TenantIdentity.tenant(slug, "tenant_" + slug.replace('-', '_')));
    }

    // ---------------------------------------------------------------- the customer e-mails, one by one

    private static final Consumer<EmailServiceImpl> RECEIPT = s -> s.sendCustomerReceipt(payment());
    private static final Consumer<EmailServiceImpl> STATUS = s -> s.notifyCustomerOnOrderStatusChange(
            new OrderStatusChangeEvent("PB-1", "buyer@shop.test", OrderProcessingStatus.DELIVERED, SLUG));
    private static final Consumer<EmailServiceImpl> RESET = s -> s.sendForgotPasswordEmail("buyer@shop.test", "Buyer", "tok", SLUG);
    private static final Consumer<EmailServiceImpl> OTP = s -> s.sendOtpEmail("buyer@shop.test", "123456", SLUG, OtpPurpose.VERIFY_EMAIL);

    /** Store name in every header / footer marker and in the From name; APP_NAME nowhere. */
    private static void assertStoreBranded(MailMessage m, String store) {
        assertThat(m.html()).contains(store).doesNotContain(APP);
        List<String> markers = markers(m.html());
        assertThat(markers).as("header and footer").hasSize(2).containsOnly(store);
        assertThat(m.fromName()).isEqualTo(store);
    }

    private static void assertPlatformBranded(MailMessage m) {
        assertThat(m.html()).contains(APP).doesNotContain(STORE);
        assertThat(markers(m.html())).as("header and footer").hasSize(2).containsOnly(APP);
        assertThat(m.fromName()).as("the configured sender name (APP_NAME by default)").isNull();
    }

    @Test
    void orderReceipt_showsTheStoreName() {
        outboxWorkerOf(SLUG);
        MailMessage m = send(service(), RECEIPT);
        assertStoreBranded(m, STORE);
        assertThat(m.html()).contains("This is a service email from <span>" + STORE + "</span>").contains("Visit " + STORE);
    }

    @Test
    void orderStatusUpdate_showsTheStoreName() {
        MailMessage m = send(service(), STATUS);
        assertStoreBranded(m, STORE);
        assertThat(m.html()).contains("Thank you for shopping with " + STORE);
    }

    @Test
    void forgotPassword_showsTheStoreName() {
        MailMessage m = send(service(), RESET);
        assertStoreBranded(m, STORE);
        assertThat(m.html()).contains("your " + STORE + " account");
    }

    @Test
    void customerOtp_showsTheStoreName() {
        MailMessage m = send(service(), OTP);
        assertStoreBranded(m, STORE);
        assertThat(m.html()).contains("finish creating your " + STORE + " account");
    }

    @Test
    void storeLoginLink_showsTheStoreName() {
        MailMessage m = send(service(), s -> s.sendStoreLoginLinkEmail("owner@shop.test", STORE, SLUG));
        assertThat(m.html()).contains("Sign in to " + STORE).doesNotContain(APP);
        assertThat(m.fromName()).isEqualTo(STORE);
    }

    // ---------------------------------------------------------------- the platform / owner-facing e-mails

    @Test
    void adminPaymentNotification_keepsAppName() {
        outboxWorkerOf(SLUG);
        assertPlatformBranded(send(service(), s -> s.sendAdminOrderNotification(payment())));
    }

    @Test
    void adminNewOrderNotification_keepsAppName() {
        outboxWorkerOf(SLUG);
        assertPlatformBranded(send(service(), s -> s.notifyAdminOnSuccessfulOrderCreation(payment().getOrder())));
    }

    @Test
    void ownerSignupOtp_keepsAppName() {
        MailMessage m = send(service(), s -> s.sendOwnerSignupOtpEmail("owner@shop.test", "123456"));
        assertPlatformBranded(m);
        assertThat(m.html()).contains("setting up your store on " + APP);
    }

    @Test
    void billingNotification_keepsTheConfiguredSenderName() {
        BillingMailService billing = new BillingMailService(sent::add, engine(), "billing@shop.test", new com.app.config.brand.BrandProperties("Platformname Test"));
        billing.send("TRIAL_REMINDER", "owner@shop.test", Map.of("shopName", STORE, "daysLeft", "3"));
        assertThat(sent).singleElement().extracting(MailMessage::fromName).isNull();
    }

    @Test
    void twoAppNames_onlyThePlatformMailsChange() {
        for (String app : new String[]{"Brandtest", "Northwind Market"}) {
            outboxWorkerOf(SLUG);
            EmailServiceImpl s = service(app, Map.of(SLUG, STORE));
            assertThat(send(s, x -> x.sendAdminOrderNotification(payment())).html()).contains(app);
            assertThat(send(s, x -> x.sendOwnerSignupOtpEmail("o@shop.test", "1")).html()).contains(app);
            for (Consumer<EmailServiceImpl> kind : List.of(RECEIPT, STATUS, RESET, OTP)) {
                assertThat(send(s, kind).html()).contains(STORE).doesNotContain(app);
            }
        }
    }

    // ---------------------------------------------------------------- name source, fallback, tenant

    @Test
    void blankOrMissingRegisteredName_fallsBackToTheSlug_neverAppName() {
        for (Map<String, String> registry : List.of(Map.of(SLUG, "  "), Map.<String, String>of())) {
            EmailServiceImpl s = service(APP, registry);
            outboxWorkerOf(SLUG);
            for (Consumer<EmailServiceImpl> kind : List.of(RECEIPT, STATUS, RESET, OTP)) {
                assertStoreBranded(send(s, kind), SLUG);
            }
            assertThat(send(s, x -> x.sendStoreLoginLinkEmail("owner@shop.test", " ", SLUG)).fromName()).isEqualTo(SLUG);
        }
    }

    @Test
    void theBoundTenantsName_isUsedOnlyForThatTenant() {
        // a worker bound to ANOTHER store (with its name) must not lend that name to this store's mail
        TenantContext.set(TenantIdentity.tenant(7L, "bravo", "tenant_bravo", "Bravo Goods"));
        EmailServiceImpl s = service(APP, Map.of(SLUG, STORE, "bravo", "Bravo Goods"));
        for (Consumer<EmailServiceImpl> kind : List.of(STATUS, RESET, OTP)) {
            MailMessage m = send(s, kind);
            assertStoreBranded(m, STORE);
            assertThat(m.html()).doesNotContain("Bravo Goods");
        }
        // the bound tenant's own name is used for its own mail (RECEIPT-02 display name)
        EmailServiceImpl noRegistry = service(APP, Map.of());
        assertStoreBranded(send(noRegistry, x -> x.sendOtpEmail("b@shop.test", "1", "bravo", OtpPurpose.SIGN_IN)), "Bravo Goods");
        assertStoreBranded(send(noRegistry, RECEIPT), "Bravo Goods");
    }

    @Test
    void noTenant_theStoreMailIsNotSentUnderAnotherName() {
        EmailServiceImpl s = service();
        int before = sent.size();
        s.sendOtpEmail("buyer@shop.test", "123456", null, OtpPurpose.VERIFY_EMAIL);
        s.sendForgotPasswordEmail("buyer@shop.test", "Buyer", "tok", null);
        s.notifyCustomerOnOrderStatusChange(new OrderStatusChangeEvent("PB-1", "buyer@shop.test", OrderProcessingStatus.DELIVERED, null));
        assertThat(sent).hasSize(before);
        TenantContext.set(TenantIdentity.platform());
        assertThatThrownBy(() -> s.sendCustomerReceipt(payment())).isInstanceOf(MailNotSentException.class);
        assertThat(sent).hasSize(before);
    }

    // ---------------------------------------------------------------- escaping

    @Test
    void theStoreNameIsEscaped() {
        String hostile = "<b>A & B</b> \"Q\"";
        EmailServiceImpl s = service(APP, Map.of(SLUG, hostile));
        outboxWorkerOf(SLUG);
        List<Consumer<EmailServiceImpl>> kinds = List.of(RECEIPT, STATUS, RESET, OTP,
                x -> x.sendStoreLoginLinkEmail("owner@shop.test", hostile, SLUG));
        for (Consumer<EmailServiceImpl> kind : kinds) {
            MailMessage m = send(s, kind);
            assertThat(m.html()).doesNotContain("<b>A").doesNotContain("\"Q\"").contains("&lt;b&gt;A &amp; B&lt;/b&gt; &quot;Q&quot;");
            assertThat(m.fromName()).isEqualTo(hostile); // quoted by the transport (MailTransportFromHeaderTest)
        }
    }

    @Test
    void theAppNameIsEscaped() {
        outboxWorkerOf(SLUG);
        String html = send(service("A&B <i>", Map.of(SLUG, STORE)), s -> s.sendAdminOrderNotification(payment())).html();
        assertThat(html).contains("A&amp;B &lt;i&gt;").doesNotContain("<i>");
    }

    /**
     * EMAIL-01: every template is built on the shared layout, whose header and footer name come from {@code brandName}
     * (escaped th:text, never th:utext or an unescaped inline); no template names a product or uses appName.
     */
    @ParameterizedTest
    @ValueSource(strings = {"forgot-password", "order-receipt", "order-status-update", "success-order", "success-payment", "verify-otp",
            "store-login-link", "billing-notification"})
    void everyTemplateUsesTheLayout_whoseNameComesFromBrandName(String template) throws IOException {
        String html = read("templates/" + template + ".html");
        assertThat(html).contains("~{email/layout :: page(");
        assertThat(html).doesNotContain("appName").doesNotContain("th:utext").doesNotContain("[(");
        String layout = read("templates/email/layout.html");
        assertThat(layout).containsPattern("data-brand=\"header\"[^>]*th:text=\"\\$\\{brandName}\"")
                .containsPattern("data-brand=\"footer\" th:text=\"\\$\\{brandName}\"")
                .doesNotContain("appName").doesNotContain("th:utext").doesNotContain("[(");
    }

    private static List<String> markers(String html) {
        List<String> out = new ArrayList<>();
        Matcher m = BRAND_MARKER.matcher(html);
        while (m.find()) {
            out.add(m.group(1).replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\""));
        }
        return out;
    }

    static Payment payment() {
        User u = new User();
        u.setEmail("buyer@shop.test");
        u.setFullName("Buyer");
        Order o = new Order();
        o.setId(1L);
        o.setOrderNumber("PB-1");
        o.setUser(u);
        o.setSubtotal(new Money(new BigDecimal("10.00"), CurrencyCode.GHS));
        o.setDiscountAmount(new Money(BigDecimal.ZERO, CurrencyCode.GHS));
        o.setTotalAmount(new Money(new BigDecimal("10.00"), CurrencyCode.GHS));
        o.setCreatedAt(LocalDateTime.of(2026, 1, 1, 10, 0));
        Payment p = new Payment();
        p.setId(1L);
        p.setSystemReference("SYS-1");
        p.setProviderPaymentReference("T-1");
        p.setCustomerEmail("buyer@shop.test");
        p.setPaidAt(LocalDateTime.of(2026, 1, 1, 10, 5));
        p.setOrder(o);
        return p;
    }

    private static String read(String resource) throws IOException {
        try (InputStream in = EmailTemplatesBrandTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
