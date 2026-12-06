package com.app.mapper;

import com.app.dto.customer.CustomerDataResponse;
import com.app.enums.CurrencyCode;
import com.app.model.Money;
import com.app.projection.CustomerOrderSummary;

public class CustomerDataMapper {
    private CustomerDataMapper(){
        throw new IllegalStateException("Utility class");
    }

    public static CustomerDataResponse toCustomerDataResponse(CustomerOrderSummary summary){
        return CustomerDataResponse.builder()
                .id(summary.getUserId())
                .fullName(summary.getFullName())
                .email(summary.getEmail())
                .orderCount(summary.getTotalOrders())
                .totalSpent(new Money(summary.getTotalAmountSpent(), CurrencyCode.GHS).toString())
                .isActive(summary.getIsActive())
                .dateJoined(summary.getCreatedAt() != null ? summary.getCreatedAt().toLocalDate() : null)
                .lastOrderDate(summary.getLastOrderAt() != null ? summary.getLastOrderAt().toLocalDate() : null)
                .build();
    }
}
