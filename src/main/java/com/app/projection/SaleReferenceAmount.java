package com.app.projection;

import com.app.enums.InventoryReferenceType;

import java.math.BigDecimal;

/** Total sold amount for one product grouped by its originating reference (order). */
public interface SaleReferenceAmount {
    InventoryReferenceType getReferenceType();
    String getReferenceId();
    BigDecimal getAmount();
}
