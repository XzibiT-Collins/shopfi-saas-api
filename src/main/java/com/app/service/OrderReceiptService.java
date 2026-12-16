package com.app.service;

import com.app.dto.order.receipt.OrderReceiptItemResponse;
import com.app.dto.order.receipt.OrderReceiptResponse;
import com.app.enums.FrontDeskPermission;
import com.app.enums.UserRole;
import com.app.exception.ApiCodeException;
import com.app.mapper.DeliveryDetailMapper;
import com.app.mapper.OrderMapper;
import com.app.mapper.OrderTaxMapper;
import com.app.model.Money;
import com.app.model.Order;
import com.app.model.Payment;
import com.app.model.User;
import com.app.notification.StoreNameResolver;
import com.app.repository.OrderRepository;
import com.app.repository.PaymentRepository;
import com.app.service.interfaces.FrontDeskAccessService;
import com.app.tenancy.TenantContext;
import com.app.utils.AuthUserUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * MEDIA-01 (owner item 6): the receipt of an online order. ADMIN: any order of the store; FRONT_DESK: any order of
 * the store with the {@code ONLINE_ORDER_RECEIPT_VIEW} permission (403 without it); CUSTOMER: only their own orders,
 * anyone else's (or an unknown number) is 404 ORDER_NOT_FOUND, never a 403, so order numbers cannot be probed. The
 * order is read from the request's tenant schema, so another store's order is also a 404.
 */
@Service
@RequiredArgsConstructor
public class OrderReceiptService {

    public static final String CHANNEL_ONLINE = "ONLINE";

    private final OrderRepository orderRepository;
    private final PaymentRepository paymentRepository;
    private final AuthUserUtil authUserUtil;
    private final FrontDeskAccessService frontDeskAccessService;
    private final StoreNameResolver storeNameResolver;

    @Transactional(readOnly = true)
    public OrderReceiptResponse receipt(String orderNumber) {
        User caller = authUserUtil.getCurrentUser();
        if (caller.getRoles() == UserRole.FRONT_DESK) {
            frontDeskAccessService.requireAccess(FrontDeskPermission.ONLINE_ORDER_RECEIPT_VIEW);
        }
        String number = orderNumber == null ? "" : orderNumber.trim().toUpperCase(Locale.ROOT);
        boolean staff = caller.getRoles() == UserRole.ADMIN || caller.getRoles() == UserRole.FRONT_DESK;
        Order order = (staff ? orderRepository.findByOrderNumber(number) : orderRepository.findByOrderNumberAndUser(number, caller))
                .orElseThrow(() -> new ApiCodeException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found."));
        Payment payment = paymentRepository.findAllByOrderIn(List.of(order)).stream()
                .max(Comparator.comparing(Payment::getId)).orElse(null);
        return toReceipt(order, payment);
    }

    private OrderReceiptResponse toReceipt(Order order, Payment payment) {
        Money subtotal = order.getSubtotal();
        BigDecimal auto = amount(order.getAutomaticDiscountAmount());
        String currency = subtotal.getCurrencyCode() != null ? subtotal.getCurrencyCode().name() : null;
        Money zero = new Money(BigDecimal.ZERO, subtotal.getCurrencyCode());
        User owner = order.getUser();
        return OrderReceiptResponse.builder()
                .storeName(storeNameResolver.forTenant(TenantContext.getSlug()))
                .orderNumber(order.getOrderNumber())
                .channel(CHANNEL_ONLINE)
                .orderedAt(OrderMapper.toUtc(order.getCreatedAt()))
                .paidAt(payment != null ? OrderMapper.toUtc(payment.getPaidAt()) : null)
                .paymentStatus(order.getStatus())
                .paymentMethod(payment != null ? payment.getPaymentMethod() : null)
                .paymentReference(payment != null ? payment.getProviderPaymentReference() : null)
                .deliveryStatus(order.getDeliveryStatus())
                .customerName(owner != null ? owner.getFullName() : null)
                .customerEmail(owner != null ? owner.getEmail() : null)
                .deliveryAddress(order.getDeliveryDetail() != null
                        ? DeliveryDetailMapper.toDeliveryDetailResponse(order.getDeliveryDetail()) : null)
                .items(order.getItems().stream()
                        .map(i -> new OrderReceiptItemResponse(i.getProductName(), i.getSku(), i.getQuantity(),
                                i.getUnitPrice() != null ? i.getUnitPrice().toString() : null,
                                i.getTotalPrice() != null ? i.getTotalPrice().toString() : null))
                        .toList())
                .originalSubtotal(new Money(amount(subtotal).add(auto), subtotal.getCurrencyCode()).toString())
                .automaticDiscountAmount(orZero(order.getAutomaticDiscountAmount(), zero))
                .subtotal(subtotal.toString())
                .couponCode(order.getCoupon() != null ? order.getCoupon().getCode() : null)
                .discountAmount(orZero(order.getDiscountAmount(), zero))
                .taxes(order.getTaxes().stream().map(OrderTaxMapper::toOrderTaxResponse).toList())
                .totalTaxAmount(orZero(order.getTotalTaxAmount(), zero))
                .totalAmount(order.getTotalAmount().toString())
                .totalAmountValue(order.getTotalAmount().getAmount())
                .currency(currency)
                .refundRequired(payment != null && payment.isRefundRequired())
                .cancelledAt(OrderMapper.toUtc(order.getCancelledAt()))
                .returnedAt(OrderMapper.toUtc(order.getReturnedAt()))
                .build();
    }

    private static String orZero(Money money, Money zero) {
        return (money != null && money.getAmount() != null ? money : zero).toString();
    }

    private static BigDecimal amount(Money money) {
        return money != null && money.getAmount() != null ? money.getAmount() : BigDecimal.ZERO;
    }
}
