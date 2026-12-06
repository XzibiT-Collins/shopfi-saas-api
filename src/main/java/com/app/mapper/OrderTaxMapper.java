package com.app.mapper;

import com.app.dto.tax.OrderTaxResponse;
import com.app.model.OrderTax;

public class OrderTaxMapper {
    private OrderTaxMapper(){
        throw new IllegalStateException("Utility class");
    }

    public static OrderTaxResponse toOrderTaxResponse(OrderTax orderTax){
        return OrderTaxResponse.builder()
                .id(orderTax.getId())
                .taxName(orderTax.getTaxName())
                .taxAmount(orderTax.getTaxAmount().getAmount())
                .taxRate(orderTax.getTaxRate())
                .taxRatePercent(orderTax.getTaxRate())
                .taxCode(orderTax.getTaxCode())
                .currency(orderTax.getTaxAmount().getCurrencyCode() == null ? null : orderTax.getTaxAmount().getCurrencyCode().name())
                .taxAmountFormatted(orderTax.getTaxAmount().toString())
                .build();
    }
}
