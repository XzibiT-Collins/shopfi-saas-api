package com.app.dto.site_visit;

import com.app.projection.PageVisitMetric;
import lombok.Builder;

import java.math.BigDecimal;
import java.util.List;

@Builder
public record SiteVisitMetric(
        Long totalVisits,
        Long totalUniqueVisitors,
        Long totalPageViews,
        BigDecimal uniqueVisitToOrderConversionRate,
        List<PageVisitMetric> top5MostVisitedPages
) {}
