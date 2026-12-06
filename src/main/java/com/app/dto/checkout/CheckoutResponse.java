package com.app.dto.checkout;

import com.app.dto.payment.response.PaystackInitiateTransactionResponse;
import com.app.enums.PaymentStatus;
import lombok.Builder;

import java.time.OffsetDateTime;

/**
 * Checkout result. {@code status}/{@code message}/{@code data} keep the Paystack initialise shape (back compatible);
 * the order fields are new (PAY-01).
 */
@Builder
public record CheckoutResponse(
        boolean status,
        String message,
        PaystackInitiateTransactionResponse.Data data,
        Long orderId,
        String orderNumber,
        PaymentStatus paymentStatus,
        String totalAmount,
        OffsetDateTime expiresAt,
        boolean idempotentReplay
) {}
