package com.app.dto.analytics;

import java.math.BigDecimal;

public record RevenueDataPointResponse(
        String name,
        BigDecimal revenue
) {}
