package com.app.dto.sales;

import com.app.dto.PageResponse;
import com.app.enums.CurrencyCode;
import com.app.enums.SalesAnalyticsSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Per-product sale detail: every individual sale of one product in [from, to]. */
public record ProductSalesDetailResponse(
        Long productId,
        String productName,
        String sku,
        String imageUrl,
        Integer remainingStockGlobal,
        List<LocationStockEntry> remainingByLocation,
        LocalDate from,
        LocalDate to,
        SalesAnalyticsSource source,
        PageResponse<SaleLineResponse> sales,
        long totalQuantitySold,
        BigDecimal totalAmountSold,
        CurrencyCode currency
) {
}
