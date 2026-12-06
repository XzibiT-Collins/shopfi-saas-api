package com.app.projection;

import com.app.enums.WalkInOrderStatus;

public interface WalkInOrderStatusProjection {
    WalkInOrderStatus getStatus();
    Long getCount();
}
