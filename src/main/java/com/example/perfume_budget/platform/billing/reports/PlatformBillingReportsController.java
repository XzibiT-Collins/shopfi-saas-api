package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.dto.CustomApiResponse;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

/**
 * SUPER_ADMIN billing reports (billing.md 14; BILL-07). Platform-wide aggregates (no tenant scope, no member PII; the export lists
 * tenant slugs and plan codes only). Never plan-gated. Read-only: no write, no Paystack call, nothing cached.
 */
@RestController
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequestMapping("/api/v1/platform/billing/reports")
public class PlatformBillingReportsController {

    private final ReportsService reports;
    private final BillingSettingsService settings;

    public PlatformBillingReportsController(ReportsService reports, BillingSettingsService settings) {
        this.reports = reports;
        this.settings = settings;
    }

    private ReportQuery query(String from, String to, String environment, String planId, String interval, Map<String, String> extra) {
        return ReportQuery.parse(from, to, environment, planId, interval, settings.current().activeEnvironment(), extra);
    }

    @GetMapping("/summary")
    public ResponseEntity<CustomApiResponse<ReportViews.Summary>> summary(@RequestParam(required = false) String from,
                                                                          @RequestParam(required = false) String to,
                                                                          @RequestParam(required = false) String environment,
                                                                          @RequestParam(required = false) String planId,
                                                                          @RequestParam(required = false) String interval) {
        ReportQuery q = query(from, to, environment, planId, interval, Map.of());
        return noStore(CustomApiResponse.success(reports.summary(q)));
    }

    @GetMapping("/timeseries")
    public ResponseEntity<CustomApiResponse<ReportViews.Series>> timeseries(@RequestParam(required = false) String metric,
                                                                            @RequestParam(required = false) String granularity,
                                                                            @RequestParam(required = false) String from,
                                                                            @RequestParam(required = false) String to,
                                                                            @RequestParam(required = false) String environment,
                                                                            @RequestParam(required = false) String planId,
                                                                            @RequestParam(required = false) String interval) {
        ReportQuery q = query(from, to, environment, planId, interval, ReportsService.seriesErrors(metric, granularity));
        return noStore(CustomApiResponse.success(reports.timeseries(q, metric, granularity)));
    }

    @GetMapping("/export.csv")
    public void export(@RequestParam(required = false) String from, @RequestParam(required = false) String to,
                       @RequestParam(required = false) String environment, @RequestParam(required = false) String planId,
                       @RequestParam(required = false) String interval, HttpServletResponse response) throws IOException {
        ReportQuery q = query(from, to, environment, planId, interval, Map.of());
        response.setStatus(200);
        response.setContentType("text/csv; charset=utf-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"" + ReportsService.fileName(q) + "\"");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        try {
            reports.exportCsv(q, response.getOutputStream());
        } catch (com.example.perfume_budget.exception.ApiCodeException e) {
            if (!response.isCommitted()) {
                response.reset(); // BILL-07b AC4: nothing of the file was sent: the error is a plain JSON answer, not a CSV
            }
            throw e;
        }
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(body);
    }
}
