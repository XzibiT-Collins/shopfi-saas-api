package com.app.dto.sales;

/** Current on-hand quantity of a product at one storage location. */
public record LocationStockEntry(
        Long locationId,
        String locationName,
        Integer quantityOnHand
) {
}
