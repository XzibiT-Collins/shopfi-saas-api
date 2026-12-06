package com.app.dto.tax;

import com.app.model.Money;
import com.app.model.OrderTax;
import lombok.Builder;

import java.util.List;

@Builder
public record TaxCalculationResult(
        List<OrderTax> orderTaxes,
        Money totalTaxAmount,
        Money totalAmountAfterTax
) {}
