package com.app.events;

import com.app.enums.OrderProcessingStatus;
import lombok.Builder;

/**
 * An order's status changed: the customer is e-mailed after commit. BRAND-02: {@code tenantSlug} is the store of the
 * order, captured when the event is published, so the e-mail (sent on a mail worker) carries that store's name.
 */
@Builder
public record OrderStatusChangeEvent(
        String orderNumber,
        String customerEmail,
        OrderProcessingStatus status,
        String tenantSlug
) {}
