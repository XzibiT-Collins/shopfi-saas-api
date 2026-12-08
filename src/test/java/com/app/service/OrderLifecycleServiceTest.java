package com.app.service;

import com.app.enums.*;
import com.app.exception.ApiCodeException;
import com.app.model.Order;
import com.app.model.Payment;
import com.app.model.User;
import com.app.repository.InventoryAllocationRepository;
import com.app.repository.OrderRepository;
import com.app.repository.PaymentRepository;
import com.app.service.interfaces.InventoryManagementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrderLifecycleServiceTest {

    @Mock OrderRepository orderRepository;
    @Mock PaymentRepository paymentRepository;
    @Mock InventoryManagementService inventory;
    @Mock InventoryAllocationRepository allocations;
    @Mock com.app.repository.OrderAuditEventRepository audits;
    @Mock org.springframework.context.ApplicationEventPublisher events;
    @Mock CouponRedemptionService couponRedemptionService;
    @Mock BookkeepingService bookkeeping;
    @InjectMocks OrderLifecycleService service;

    private final User owner = User.builder().id(1L).build();
    private Order order;
    private Payment payment;

    @BeforeEach
    void setUp() {
        order = Order.builder().id(10L).orderNumber("ORD-1").status(PaymentStatus.INITIATED)
                .deliveryStatus(OrderProcessingStatus.PENDING).build();
        payment = Payment.builder().id(20L).order(order).status(PaymentStatus.INITIATED).build();
        lenient().when(orderRepository.findIdByOrderNumberAndUser("ORD-1", owner)).thenReturn(Optional.of(10L));
        lenient().when(orderRepository.findIdByOrderNumber("ORD-1")).thenReturn(Optional.of(10L));
        lenient().when(orderRepository.lockById(10L)).thenReturn(Optional.of(order));
        lenient().when(paymentRepository.findByOrder_OrderNumber("ORD-1")).thenReturn(Optional.of(payment));
        lenient().when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(i -> i.getArgument(0));
        order.setUser(User.builder().id(1L).email("cust@shop.test").build());
        order.setVersion(5L);
    }

    @Test
    void ownerCancelReleasesStockOnceAndCancelsOrderAndPayment() {
        Order result = service.cancelByOwner(" ord-1 ", owner);
        assertEquals(PaymentStatus.CANCELLED, result.getStatus());
        assertEquals(OrderProcessingStatus.CANCELLED, result.getDeliveryStatus());
        assertEquals(PaymentStatus.CANCELLED, payment.getStatus());
        verify(inventory, times(1)).releaseOrderInventory("ORD-1");
    }

    @Test
    void secondCancelIsIdempotentAndDoesNotReleaseAgain() {
        service.cancelByOwner("ORD-1", owner);
        service.cancelByOwner("ORD-1", owner);
        verify(inventory, times(1)).releaseOrderInventory("ORD-1");
        // API-04 rework: the coupon redemption goes back with the cancel, once
        verify(couponRedemptionService, times(1)).releaseForOrder(any());
    }

    @Test
    void notOwnedOrUnknownIs404WithSameCode() {
        when(orderRepository.findIdByOrderNumberAndUser("ORD-9", owner)).thenReturn(Optional.empty());
        ApiCodeException e = assertThrows(ApiCodeException.class, () -> service.cancelByOwner("ORD-9", owner));
        assertEquals(404, e.getStatus().value());
        assertEquals("ORDER_NOT_FOUND", e.getCode());
        verifyNoInteractions(inventory);
    }

    @Test
    void paidOrFailedOrderCannotBeCancelled() {
        for (PaymentStatus s : new PaymentStatus[]{PaymentStatus.COMPLETED, PaymentStatus.FAILED}) {
            order.setStatus(s);
            ApiCodeException e = assertThrows(ApiCodeException.class, () -> service.cancelByOwner("ORD-1", owner));
            assertEquals("ORDER_NOT_CANCELLABLE", e.getCode());
        }
        verifyNoInteractions(inventory);
    }

    @Test
    void expireCancelsUnpaidOrderWithReason() {
        assertTrue(service.expire("ORD-1", "Reservation expired after 1 hour"));
        assertEquals(PaymentStatus.CANCELLED, order.getStatus());
        assertEquals("Reservation expired after 1 hour", payment.getFailureReason());
        verify(inventory).releaseOrderInventory("ORD-1");
    }

    @Test
    void expireNeverTouchesCompletedOrder() {
        order.setStatus(PaymentStatus.COMPLETED);
        assertFalse(service.expire("ORD-1", "x"));
        verifyNoInteractions(inventory);
        verify(orderRepository, never()).save(any());
    }

    @Test
    void expireOfClosedOrderOnlyReleasesStragglersOnce() {
        order.setStatus(PaymentStatus.CANCELLED);
        when(allocations.existsByReferenceTypeAndReferenceIdAndStatus(any(), any(), any())).thenReturn(true, false);
        assertFalse(service.expire("ORD-1", "x"));
        assertFalse(service.expire("ORD-1", "x"));
        verify(inventory, times(1)).releaseOrderInventory("ORD-1");
        assertEquals(PaymentStatus.CANCELLED, order.getStatus());
    }

    // ---------------------------------------------------------------------------------------- admin (ORD-01)

    private OrderLifecycleService.AdminUpdate admin(OrderProcessingStatus to, Long version) {
        return service.adminUpdateStatus("ord-1", to, version, "boss@shop.test");
    }

    private ApiCodeException adminFails(OrderProcessingStatus to, Long version) {
        return assertThrows(ApiCodeException.class, () -> admin(to, version));
    }

    /** BRAND-02: the status e-mail is sent on a mail worker; the event names the order's store (the bound tenant). */
    @Test
    void statusEventCarriesTheStoreOfTheOrder() {
        com.app.tenancy.TenantContext.set(com.app.tenancy.TenantIdentity.tenant("acme", "tenant_acme"));
        try {
            admin(OrderProcessingStatus.CANCELLED, null);
        } finally {
            com.app.tenancy.TenantContext.clear();
        }
        org.mockito.ArgumentCaptor<com.app.events.OrderStatusChangeEvent> c =
                org.mockito.ArgumentCaptor.forClass(com.app.events.OrderStatusChangeEvent.class);
        verify(events).publishEvent(c.capture());
        assertEquals("acme", c.getValue().tenantSlug());
    }

    @Test
    void adminCancelUnpaidReleasesOnceCancelsPaymentAndAudits() {
        admin(OrderProcessingStatus.CANCELLED, null);
        assertEquals(PaymentStatus.CANCELLED, order.getStatus());
        assertEquals(PaymentStatus.CANCELLED, payment.getStatus());
        assertEquals(CancelSource.ADMIN, order.getCancelSource());
        assertEquals("boss@shop.test", order.getCancelledBy());
        assertNotNull(order.getCancelledAt());
        assertFalse(payment.isRefundRequired());
        verify(inventory, times(1)).releaseOrderInventory("ORD-1");
        verify(audits).save(argThat(e -> e.getEventType() == OrderAuditEventType.CANCELLED && !e.isRefundRequired()
                && "boss@shop.test".equals(e.getActorEmail())));
        verify(events).publishEvent(any(com.app.events.OrderStatusChangeEvent.class));
        // retry is a no-op
        admin(OrderProcessingStatus.CANCELLED, 1L);
        verify(inventory, times(1)).releaseOrderInventory("ORD-1");
        verify(audits, times(1)).save(any());
    }

    @Test
    void adminCancelPaidRestocksFromPackingAndFlagsRefund() {
        order.setStatus(PaymentStatus.COMPLETED);
        order.setDeliveryStatus(OrderProcessingStatus.PACKING);
        payment.setStatus(PaymentStatus.COMPLETED);
        admin(OrderProcessingStatus.CANCELLED, null);
        assertTrue(payment.isRefundRequired());
        assertEquals(PaymentStatus.COMPLETED, payment.getStatus());
        assertEquals(PaymentStatus.COMPLETED, order.getStatus());
        verify(inventory).restockConsumedOrderInventory(order);
        verify(inventory, never()).releaseOrderInventory(any());
        verify(audits).save(argThat(e -> e.isRefundRequired()));
    }

    @Test
    void adminCancelPaidOutForDeliveryDoesNotRestock() {
        order.setStatus(PaymentStatus.COMPLETED);
        order.setDeliveryStatus(OrderProcessingStatus.OUT_FOR_DELIVERY);
        payment.setStatus(PaymentStatus.COMPLETED);
        admin(OrderProcessingStatus.CANCELLED, null);
        assertTrue(payment.isRefundRequired());
        verify(inventory, never()).restockConsumedOrderInventory(any());
    }

    @Test
    void adminCancelOfFailedOrderOnlyClosesDeliveryAndReleasesStragglers() {
        order.setStatus(PaymentStatus.FAILED);
        payment.setStatus(PaymentStatus.FAILED);
        when(allocations.existsByReferenceTypeAndReferenceIdAndStatus(InventoryReferenceType.ORDER, "ORD-1", InventoryAllocationStatus.RESERVED)).thenReturn(true);
        admin(OrderProcessingStatus.CANCELLED, null);
        assertEquals(PaymentStatus.FAILED, order.getStatus());
        assertEquals(OrderProcessingStatus.CANCELLED, order.getDeliveryStatus());
        assertFalse(payment.isRefundRequired());
        verify(inventory).releaseOrderInventory("ORD-1");
        verify(inventory, never()).restockConsumedOrderInventory(any());
    }

    @Test
    void transitionGraphIsEnforced() {
        order.setStatus(PaymentStatus.COMPLETED);
        order.setDeliveryStatus(OrderProcessingStatus.OUT_FOR_DELIVERY);
        assertEquals("ORDER_TRANSITION_NOT_ALLOWED", adminFails(OrderProcessingStatus.PACKING, null).getCode());
        assertEquals("ORDER_TRANSITION_NOT_ALLOWED", adminFails(OrderProcessingStatus.PENDING, null).getCode());
        admin(OrderProcessingStatus.DELIVERED, null);
        assertEquals("ORDER_FINAL_STATE", adminFails(OrderProcessingStatus.PACKING, null).getCode());
        assertEquals("ORDER_FINAL_STATE", adminFails(OrderProcessingStatus.CANCELLED, null).getCode());
        assertEquals(OrderProcessingStatus.DELIVERED, order.getDeliveryStatus());
    }

    @Test
    void unpaidCannotBeDeliveredForAnyNonCompletedPayment() {
        for (PaymentStatus s : new PaymentStatus[]{PaymentStatus.PENDING, PaymentStatus.INITIATED, PaymentStatus.FAILED, PaymentStatus.CANCELLED}) {
            order.setStatus(s);
            order.setDeliveryStatus(OrderProcessingStatus.PACKING);
            assertEquals("ORDER_NOT_PAID", adminFails(OrderProcessingStatus.DELIVERED, null).getCode(), s.name());
        }
        order.setStatus(PaymentStatus.COMPLETED);
        admin(OrderProcessingStatus.DELIVERED, null);
    }

    @Test
    void versionIsCheckedAfterTheNoOpShortcut() {
        ApiCodeException e = adminFails(OrderProcessingStatus.PACKING, 4L);
        assertEquals(409, e.getStatus().value());
        assertEquals("ORDER_VERSION_CONFLICT", e.getCode());
        assertEquals(OrderProcessingStatus.PENDING, order.getDeliveryStatus());
        admin(OrderProcessingStatus.PACKING, 5L);
        assertEquals(OrderProcessingStatus.PACKING, order.getDeliveryStatus());
        admin(OrderProcessingStatus.PACKING, 1L); // same status: 200 whatever the version
    }

    @Test
    void acknowledgeRefundClearsFlagOnceAndAudits() {
        payment.setRefundRequired(true);
        service.acknowledgeRefund("ord-1", "boss@shop.test");
        assertFalse(payment.isRefundRequired());
        assertEquals("boss@shop.test", payment.getRefundAcknowledgedBy());
        assertNotNull(payment.getRefundAcknowledgedAt());
        verify(audits).save(argThat(e -> e.getEventType() == OrderAuditEventType.REFUND_ACKNOWLEDGED && "boss@shop.test".equals(e.getActorEmail())));
        ApiCodeException e = assertThrows(ApiCodeException.class, () -> service.acknowledgeRefund("ORD-1", "boss@shop.test"));
        assertEquals("REFUND_NOT_REQUIRED", e.getCode());
        assertEquals(409, e.getStatus().value());
        verify(audits, times(1)).save(any());
    }

    @Test
    void ownerCancelAndExpiryRecordTheirSource() {
        service.cancelByOwner("ORD-1", owner);
        assertEquals(CancelSource.CUSTOMER, order.getCancelSource());
        assertNull(order.getCancelledBy());
        order.setStatus(PaymentStatus.INITIATED);
        order.setDeliveryStatus(OrderProcessingStatus.PENDING);
        service.expire("ORD-1", "expired");
        assertEquals(CancelSource.EXPIRY, order.getCancelSource());
    }

    @Test
    void aVersionNewerThanTheCurrentOneIsRejectedToo() {
        ApiCodeException e = adminFails(OrderProcessingStatus.PACKING, 6L);
        assertEquals(409, e.getStatus().value());
        assertEquals("ORDER_VERSION_CONFLICT", e.getCode());
        assertEquals(OrderProcessingStatus.PENDING, order.getDeliveryStatus());
    }

    @Test
    void adminCancelOfFailedOrDeadPaymentOrderRecordsAdminAsSource() {
        for (PaymentStatus s : new PaymentStatus[]{PaymentStatus.FAILED, PaymentStatus.CANCELLED}) {
            order.setStatus(s);
            order.setDeliveryStatus(OrderProcessingStatus.PENDING);
            order.setCancelSource(null);
            payment.setStatus(s);
            admin(OrderProcessingStatus.CANCELLED, null);
            assertEquals(CancelSource.ADMIN, order.getCancelSource(), s.name());
            assertEquals("boss@shop.test", order.getCancelledBy());
            assertNotNull(order.getCancelledAt());
        }
    }

    // ------------------------------------------------------------------------------------------------------ ORD-02

    private void paid(OrderProcessingStatus from) {
        order.setStatus(PaymentStatus.COMPLETED);
        order.setDeliveryStatus(from);
        payment.setStatus(PaymentStatus.COMPLETED);
    }

    @Test
    void paidCancelBeforeDispatchRestocksThenReversesRevenueAndGoodsInLockOrder() {
        for (OrderProcessingStatus from : new OrderProcessingStatus[]{OrderProcessingStatus.PENDING, OrderProcessingStatus.PACKING}) {
            clearInvocations(inventory, bookkeeping);
            paid(from);
            admin(OrderProcessingStatus.CANCELLED, null);
            org.mockito.InOrder io = inOrder(inventory, bookkeeping);
            io.verify(inventory).restockConsumedOrderInventory(order);
            io.verify(bookkeeping).recordSaleReversal(order, true, true, "boss@shop.test");
            verifyNoMoreInteractions(bookkeeping);
        }
    }

    @Test
    void paidCancelOutForDeliveryReversesRevenueButNotGoods() {
        paid(OrderProcessingStatus.OUT_FOR_DELIVERY);
        admin(OrderProcessingStatus.CANCELLED, null);
        verify(bookkeeping).recordSaleReversal(order, true, false, "boss@shop.test");
        verify(inventory, never()).restockConsumedOrderInventory(any());
    }

    // ------------------------------------------------------------------------------------------------------ ORD-02b

    @Test
    void paidCancelGivesTheCouponRedemptionBackAfterTheBooks() {
        for (OrderProcessingStatus from : new OrderProcessingStatus[]{OrderProcessingStatus.PENDING,
                OrderProcessingStatus.PACKING, OrderProcessingStatus.OUT_FOR_DELIVERY}) {
            clearInvocations(bookkeeping, couponRedemptionService, orderRepository);
            paid(from);
            admin(OrderProcessingStatus.CANCELLED, null);
            // coupon LAST (its UPDATE is deferred to commit anyway): after the stock and ledger writes, before the save
            org.mockito.InOrder io = inOrder(bookkeeping, couponRedemptionService, orderRepository);
            io.verify(bookkeeping).recordSaleReversal(eq(order), eq(true), anyBoolean(), eq("boss@shop.test"));
            io.verify(couponRedemptionService).releaseForOrder(order);
            io.verify(orderRepository).saveAndFlush(order);
        }
    }

    @Test
    void repeatedPaidCancelReleasesTheCouponOnce() {
        paid(OrderProcessingStatus.PACKING);
        admin(OrderProcessingStatus.CANCELLED, null);
        admin(OrderProcessingStatus.CANCELLED, null); // same status: no-op
        verify(couponRedemptionService, times(1)).releaseForOrder(any());
    }

    @Test
    void aStatusChangeOfAPaidOrderKeepsTheCoupon() {
        paid(OrderProcessingStatus.PENDING);
        admin(OrderProcessingStatus.PACKING, null);
        admin(OrderProcessingStatus.DELIVERED, null);
        verifyNoInteractions(couponRedemptionService);
    }

    @Test
    void unpaidOrFailedCancelNeverTouchesTheBooks() {
        admin(OrderProcessingStatus.CANCELLED, null);
        order.setStatus(PaymentStatus.FAILED);
        order.setDeliveryStatus(OrderProcessingStatus.PENDING);
        payment.setStatus(PaymentStatus.FAILED);
        admin(OrderProcessingStatus.CANCELLED, null);
        verifyNoInteractions(bookkeeping);
    }

    @Test
    void repeatedPaidCancelReversesOnce() {
        paid(OrderProcessingStatus.PACKING);
        admin(OrderProcessingStatus.CANCELLED, null);
        admin(OrderProcessingStatus.CANCELLED, null);
        verify(bookkeeping, times(1)).recordSaleReversal(any(), anyBoolean(), anyBoolean(), any());
        verify(inventory, times(1)).restockConsumedOrderInventory(any());
    }

    @Test
    void x20_failedPaymentCancelAuditCarriesAnOutstandingRefund() {
        // PAY-01 late payment on a FAILED order without stock: payment COMPLETED + refund flagged, order still FAILED
        order.setStatus(PaymentStatus.FAILED);
        payment.setStatus(PaymentStatus.COMPLETED);
        payment.setRefundRequired(true);
        admin(OrderProcessingStatus.CANCELLED, null);
        verify(audits).save(argThat(e -> e.getEventType() == OrderAuditEventType.CANCELLED && e.isRefundRequired()));
        assertTrue(payment.isRefundRequired());
        verifyNoInteractions(bookkeeping);
    }

    @Test
    void x20_failedPaymentCancelWithoutARefundAuditsFalse() {
        order.setStatus(PaymentStatus.FAILED);
        payment.setStatus(PaymentStatus.FAILED);
        admin(OrderProcessingStatus.CANCELLED, null);
        verify(audits).save(argThat(e -> e.getEventType() == OrderAuditEventType.CANCELLED && !e.isRefundRequired()));
    }

    @Test
    void x20_aStatusChangeIsNeverAuditedAsARefund() {
        paid(OrderProcessingStatus.PENDING);
        payment.setRefundRequired(true);
        admin(OrderProcessingStatus.PACKING, null);
        verify(audits).save(argThat(e -> e.getEventType() == OrderAuditEventType.STATUS_CHANGED && !e.isRefundRequired()));
    }

    @Test
    void acknowledgeSettlesTheRefundInTheBooksOnce() {
        payment.setRefundRequired(true);
        service.acknowledgeRefund("ORD-1", "boss@shop.test");
        assertThrows(ApiCodeException.class, () -> service.acknowledgeRefund("ORD-1", "boss@shop.test"));
        verify(bookkeeping, times(1)).recordRefundPaid(order, "boss@shop.test");
    }

    @Test
    void returnReceivedRestocksReversesGoodsAuditsAndMovesTheVersion() {
        paid(OrderProcessingStatus.CANCELLED);
        payment.setRefundRequired(true);
        when(inventory.hasConsumedOrderInventory("ORD-1")).thenReturn(true);
        service.receiveReturn(" ord-1 ", "boss@shop.test");
        org.mockito.InOrder io = inOrder(inventory, bookkeeping, orderRepository);
        io.verify(inventory).restockConsumedOrderInventory(order);
        io.verify(bookkeeping).recordSaleReversal(order, false, true, "boss@shop.test");
        io.verify(orderRepository).saveAndFlush(order);
        assertNotNull(order.getUpdatedAt());
        verify(audits).save(argThat(e -> e.getEventType() == OrderAuditEventType.RETURN_RECEIVED && e.isRefundRequired()
                && "boss@shop.test".equals(e.getActorEmail()) && e.getOrderId() == 10L));
    }

    @Test
    void returnReceivedTwiceIsNothingToRestock() {
        paid(OrderProcessingStatus.CANCELLED);
        when(inventory.hasConsumedOrderInventory("ORD-1")).thenReturn(false);
        ApiCodeException e = assertThrows(ApiCodeException.class, () -> service.receiveReturn("ORD-1", "boss@shop.test"));
        assertEquals("NOTHING_TO_RESTOCK", e.getCode());
        assertEquals(409, e.getStatus().value());
        verify(inventory, never()).restockConsumedOrderInventory(any());
        verifyNoInteractions(bookkeeping, audits);
    }

    @Test
    void returnReceivedOnlyForPaidCancelledOrders() {
        // paid but not cancelled
        paid(OrderProcessingStatus.OUT_FOR_DELIVERY);
        assertEquals("RETURN_NOT_APPLICABLE", assertThrows(ApiCodeException.class,
                () -> service.receiveReturn("ORD-1", "boss@shop.test")).getCode());
        // cancelled but never paid
        order.setStatus(PaymentStatus.CANCELLED);
        order.setDeliveryStatus(OrderProcessingStatus.CANCELLED);
        ApiCodeException e = assertThrows(ApiCodeException.class, () -> service.receiveReturn("ORD-1", "boss@shop.test"));
        assertEquals("RETURN_NOT_APPLICABLE", e.getCode());
        assertEquals(409, e.getStatus().value());
        verify(inventory, never()).restockConsumedOrderInventory(any());
        verifyNoInteractions(bookkeeping, audits);
    }
}
