package com.app.dto.sales;

import com.app.dto.PageResponse;
import com.app.enums.CurrencyCode;
import com.app.enums.SalesAnalyticsSource;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Aggregated items-sold report: products sold in [from, to] plus overall totals. */
public record ItemsSoldReportResponse(
        LocalDate from,
        LocalDate to,
        SalesAnalyticsSource source,
        PageResponse<SoldProductSummary> products,
        long overallQuantitySold,
        BigDecimal overallAmountSold,
        CurrencyCode currency
) {
}
