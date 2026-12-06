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
import com.app.repository.DeliveryDetailRepository;
import com.app.support.TestLinkBuilders;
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
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * BRAND-01: every e-mail the store sends names the product from APP_NAME (rendered with the REAL templates and engine). Two
 * different names prove nothing is hard-coded; the retired names are caught repository-wide by BrandGuardTest.
 */
class EmailTemplatesBrandTest {

    private static TemplateEngine engine() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        return engine;
    }

    /** Sends every e-mail kind with the given product name and returns the HTML bodies, one per kind. */
    private static List<String> sendAll(String appName) {
        List<MailMessage> sent = new ArrayList<>();
        DeliveryDetailRepository addresses = mock(DeliveryDetailRepository.class);
        DeliveryDetail address = new DeliveryDetail();
        address.setPhoneNumber("0240000000");
        address.setAddressLine1("1 Main Road");
        address.setCity("Accra");
        when(addresses.findByUserAndIsDefaultTrue(any())).thenReturn(Optional.of(address));
        EmailServiceImpl service = new EmailServiceImpl(sent::add, engine(), addresses, "admin@shop.test",
                TestLinkBuilders.linkBuilder("example.test", "https://frontend.example.com/reset-password"), new BrandProperties(appName));
        Payment payment = payment();
        List<Consumer<EmailServiceImpl>> kinds = List.of(
                s -> s.sendCustomerReceipt(payment),
                s -> s.sendAdminOrderNotification(payment),
                s -> s.notifyAdminOnSuccessfulOrderCreation(payment.getOrder()),
                s -> s.sendForgotPasswordEmail("buyer@shop.test", "Buyer", "tok", "acme"),
                s -> s.sendOtpEmail("buyer@shop.test", "123456"),
                s -> s.notifyCustomerOnOrderStatusChange(new OrderStatusChangeEvent("PB-1", "buyer@shop.test", OrderProcessingStatus.DELIVERED)));
        List<String> bodies = new ArrayList<>();
        for (Consumer<EmailServiceImpl> kind : kinds) {
            int before = sent.size();
            kind.accept(service);
            assertThat(sent).as("one mail sent").hasSize(before + 1);
            bodies.add(sent.get(before).html());
        }
        return bodies;
    }

    private static Payment payment() {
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

    @Test
    void everyEmailNamesTheConfiguredProduct() {
        for (String name : new String[]{"Brandtest", "Northwind Market"}) {
            List<String> bodies = sendAll(name);
            assertThat(bodies).hasSize(6).allSatisfy(html -> assertThat(html).contains(name));
        }
    }

    @Test
    void theNameIsEscaped() {
        assertThat(sendAll("A&B <i>")).allSatisfy(html -> assertThat(html).contains("A&amp;B &lt;i&gt;").doesNotContain("<i>"));
    }

    /** No template carries a literal product name next to the brand markers: the header and footer come from appName. */
    @ParameterizedTest
    @ValueSource(strings = {"forgot-password", "order-receipt", "order-status-update", "success-order", "success-payment", "verify-otp"})
    void brandMarkersComeFromAppName(String template) throws IOException {
        String html = read("templates/" + template + ".html");
        assertThat(html).contains("<div class=\"brand-name\">[[${appName}]]</div>").contains("<div class=\"brand\">[[${appName}]]</div>");
        assertThat(html).containsPattern("&copy; 2026 \\[\\[\\$\\{appName}]]");
    }

    private static String read(String resource) throws IOException {
        try (InputStream in = EmailTemplatesBrandTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
