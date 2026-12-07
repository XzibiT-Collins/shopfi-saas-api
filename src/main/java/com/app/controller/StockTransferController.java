package com.app.controller;

import com.app.platform.plan.PlanFeature;
import com.app.entitlement.RequiresFeature;
import com.app.dto.CustomApiResponse;
import com.app.dto.inventory.request.StockTransferRequest;
import com.app.dto.inventory.response.StockTransferResponse;
import com.app.service.interfaces.StockTransferService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/inventory/transfers")
@RequiredArgsConstructor
public class StockTransferController {
    private final StockTransferService stockTransferService;

    @RequiresFeature(PlanFeature.STOCK_TRANSFERS)
    @PreAuthorize("hasAnyRole('ADMIN','FRONT_DESK')")
    @PostMapping
    public ResponseEntity<CustomApiResponse<StockTransferResponse>> transfer(
            @Valid @RequestBody StockTransferRequest request) {
        return ResponseEntity.ok(CustomApiResponse.success(
                "Stock transfer recorded",
                stockTransferService.transfer(request)
        ));
    }

    @RequiresFeature(PlanFeature.STOCK_TRANSFERS)
    @PreAuthorize("hasAnyRole('ADMIN','FRONT_DESK')")
    @GetMapping
    public ResponseEntity<CustomApiResponse<Page<StockTransferResponse>>> history(
            @RequestParam(required = false) Long productId,
            @RequestParam(required = false) Long locationId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(CustomApiResponse.success(
                stockTransferService.history(productId, locationId, page, size)
        ));
    }
}
