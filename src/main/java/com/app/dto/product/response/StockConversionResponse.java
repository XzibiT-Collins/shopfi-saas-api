package com.app.dto.product.response;

import com.app.enums.ConversionDirection;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record StockConversionResponse(
        Long id,
        String conversionNumber,
        ConversionDirection direction,
        Long fromProductId,
        String fromProductName,
        Integer fromQuantity,
        Long toProductId,
        String toProductName,
        Integer toQuantity,
        BigDecimal fromCostValue,
        BigDecimal toCostValue,
        BigDecimal varianceAmount,
        String convertedBy,
        String notes,
        LocalDateTime convertedAt
) {
}
