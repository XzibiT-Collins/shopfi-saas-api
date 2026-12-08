package com.app.handlers;

import com.app.config.brand.BrandProperties;
import com.app.enums.OrderProcessingStatus;
import com.app.events.LoginOtpEvent;
import com.app.events.OrderStatusChangeEvent;
import com.app.events.ResetPasswordEvent;
import com.app.events.UserRegistrationEvent;
import com.app.model.DeliveryDetail;
import com.app.model.Order;
import com.app.model.Payment;
import com.app.model.User;
import com.app.notification.EmailServiceImpl;
import com.app.notification.MailMessage;
import com.app.outbox.OutboxKind;
import com.app.platform.enums.TenantStatus;
import com.app.platform.model.Tenant;
import com.app.platform.service.TenantRegistryService;
import com.app.repository.DeliveryDetailRepository;
import com.app.support.TestLinkBuilders;
import com.app.support.TestStoreNames;
import com.app.tenancy.TenantContext;
import com.app.tenancy.TenantContextTaskDecorator;
import com.app.tenancy.TenantIdentity;
import com.app.tenancy.TenantRunner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * BRAND-02: store e-mails are sent on a mail worker, outside the request. The store's name must come from the RIGHT
 * tenant there: the one the event names (captured when it was published), or, for the outbox, the tenant the worker
 * has bound for the row; never a thread-local that is empty on the worker or that belongs to another store.
 */
class StoreMailTenantPropagationTest {

    private static final String SLUG = "acme-shop";
    private static final String STORE = "Acme Outfitters";

    private final List<MailMessage> sent = new CopyOnWriteArrayList<>();
    private ExecutorService plainWorker;
    private EmailServiceImpl email;

    @BeforeEach
    void setUp() {
        // a worker WITHOUT the tenant decorator: nothing of the publishing thread's context reaches it
        plainWorker = Executors.newSingleThreadExecutor();
        TemplateEngine engine = mock(TemplateEngine.class);
        when(engine.process(anyString(), any(Context.class)))
                .thenAnswer(inv -> "brand=" + ((Context) inv.getArgument(1)).getVariable("brandName"));
        DeliveryDetailRepository addresses = mock(DeliveryDetailRepository.class);
        when(addresses.findByUserAndIsDefaultTrue(any())).thenReturn(Optional.of(new DeliveryDetail()));
        email = new EmailServiceImpl(sent::add, engine, addresses, "admin@shop.test",
                TestLinkBuilders.linkBuilder("example.test", "https://frontend.example.com/reset-password"),
                new BrandProperties("Platformname Test"), TestStoreNames.resolver(Map.of(SLUG, STORE, "bravo", "Bravo Goods")));
    }

    @AfterEach
    void tearDown() {
        plainWorker.shutdownNow();
        TenantContext.clear();
    }

    private void drain() throws InterruptedException {
        plainWorker.shutdown();
        assertThat(plainWorker.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    private void assertAllFrom(String store, int count) {
        assertThat(sent).hasSize(count).allSatisfy(m -> {
            assertThat(m.fromName()).isEqualTo(store);
            assertThat(m.html()).isEqualTo("brand=" + store);
        });
    }

    @Test
    void eventMails_onAWorkerWithoutContext_carryTheEventsStore() throws Exception {
        MailDispatcher dispatcher = new MailDispatcher(plainWorker);
        // the publishing thread is bound to ANOTHER store: it must not matter either
        TenantContext.set(TenantIdentity.tenant(7L, "bravo", "tenant_bravo", "Bravo Goods"));
        new OTPEmailSendHandler(email, dispatcher).handleUserRegistrationOtpEvent(new UserRegistrationEvent("b@shop.test", "1", SLUG));
        new OTPEmailSendHandler(email, dispatcher).handleLoginOtpEvent(new LoginOtpEvent("b@shop.test", "2", SLUG));
        new ForgotPasswordHandler(email, dispatcher).handlePasswordResetEvent(new ResetPasswordEvent("b@shop.test", "B", "tok", SLUG));
        new OrderStatusHandler(email, dispatcher).handleOrderStatusChangeEvent(
                new OrderStatusChangeEvent("PB-1", "b@shop.test", OrderProcessingStatus.OUT_FOR_DELIVERY, SLUG));
        drain();
        assertAllFrom(STORE, 4);
    }

    @Test
    void outboxReceipt_onTheMailExecutor_carriesTheDrainedTenantsStore() throws Exception {
        TenantRegistryService registry = mock(TenantRegistryService.class);
        when(registry.findByStatus(TenantStatus.ACTIVE)).thenReturn(List.of(
                Tenant.builder().id(1L).slug(SLUG).schemaName("tenant_acme_shop").displayName(STORE).build()));
        ThreadPoolTaskExecutor mailExecutor = new ThreadPoolTaskExecutor(); // as AsyncConfig: with the tenant decorator
        mailExecutor.setCorePoolSize(1);
        mailExecutor.setTaskDecorator(new TenantContextTaskDecorator());
        mailExecutor.setWaitForTasksToCompleteOnShutdown(true);
        mailExecutor.setAwaitTerminationSeconds(10);
        mailExecutor.initialize();
        try {
            MailDispatcher dispatcher = new MailDispatcher(mailExecutor);
            // OutboxDrainer: TenantRunner binds each active tenant, rows are handed off to the mail executor
            new TenantRunner(registry).forEachActiveTenant(() -> dispatcher.handOff(OutboxKind.PAYMENT_RECEIPT, "payment 1",
                    () -> email.sendCustomerReceipt(payment())));
        } finally {
            mailExecutor.shutdown();
        }
        assertAllFrom(STORE, 1);
    }

    private static Payment payment() {
        User u = new User();
        u.setEmail("b@shop.test");
        Order o = new Order();
        o.setOrderNumber("PB-1");
        o.setUser(u);
        Payment p = new Payment();
        p.setId(1L);
        p.setOrder(o);
        return p;
    }
}
