package com.app.dto.admin_dashboard;

import com.app.projection.DailyRevenueMetric;
import com.app.projection.TopCompositionMetric;
import lombok.Builder;

import java.util.List;

@Builder
public record DashboardMetrics(
        String totalRevenue,
        OrderCountMetric orderCountMetric,
        Long totalCustomers,
        Long totalProducts,
        Long totalSiteVisits,
        List<DailyRevenueMetric> dailyRevenueMetric,
        List<TopCompositionMetric> top5Compositions
) {}
