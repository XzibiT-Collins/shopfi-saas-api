package com.app.projection;

import com.app.enums.OrderProcessingStatus;

public interface OnlineOrderStatusProjection {
    OrderProcessingStatus getDeliveryStatus();
    Long getCount();
}
