package com.app.events;

import com.app.enums.OrderProcessingStatus;
import lombok.Builder;

@Builder
public record OrderStatusChangeEvent(
        String orderNumber,
        String customerEmail,
        OrderProcessingStatus status
) {}
