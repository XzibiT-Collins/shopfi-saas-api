package com.app.dto.analytics;

import java.math.BigDecimal;

public record ProfitDataPointResponse(
        String name,
        BigDecimal grossProfit,
        BigDecimal netProfit
) {}
