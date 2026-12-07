package com.app.service.interfaces;

import com.app.dto.PageResponse;
import com.app.dto.admin_dashboard.DashboardMetrics;
import com.app.dto.coupon.response.CouponMetricResponse;
import com.app.dto.customer.CustomerDataResponse;
import com.app.dto.customer.CustomerFullDetailsResponse;
import com.app.dto.order.OrderListResponse;
import com.app.dto.order.OrderResponse;
import com.app.dto.product.response.MostPurchaseProductResponse;
import com.app.dto.site_visit.SiteVisitMetric;
import com.app.dto.analytics.SalesAnalyticsResponse;
import com.app.enums.SalesAnalyticsGranularity;
import com.app.enums.SalesAnalyticsSource;
import com.app.projection.LowStockProduct;
import com.app.projection.TopCustomer;
import jakarta.annotation.Nullable;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.time.LocalDate;
import java.util.List;

public interface AdminMetricService {
    PageResponse<CustomerDataResponse> getCustomers(String search, String sortBy, Sort.Direction direction, Pageable pageable);
    MostPurchaseProductResponse getProductMetrics(Long productId, @Nullable LocalDate from, @Nullable LocalDate to);
    CouponMetricResponse getCouponMetrics();
    List<MostPurchaseProductResponse> getMostPurchasedProduct();
    SiteVisitMetric getSiteVisitMetric(@Nullable LocalDate from, @Nullable LocalDate to);
    DashboardMetrics getDashboardMetrics();
    List<LowStockProduct> getLowStockProducts();
    List<TopCustomer> getTopCustomers();
    CustomerFullDetailsResponse getCustomerDetails(Long userId);
    PageResponse<OrderListResponse> getCustomerOrders(Long userId, Pageable pageable);
    SalesAnalyticsResponse getSalesAnalytics(
            SalesAnalyticsSource source,
            SalesAnalyticsGranularity granularity,
            LocalDate from,
            LocalDate to);
}
