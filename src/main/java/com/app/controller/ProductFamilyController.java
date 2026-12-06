package com.app.controller;

import com.app.platform.plan.PlanFeature;
import com.app.entitlement.RequiresFeature;
import com.app.dto.CustomApiResponse;
import com.app.dto.product.response.AvailableUomsResponse;
import com.app.dto.product.response.ProductFamilySummaryResponse;
import com.app.service.interfaces.ProductFamilyService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/product-families")
@RequiredArgsConstructor
public class ProductFamilyController {

    private final ProductFamilyService productFamilyService;

    @RequiresFeature(PlanFeature.PRODUCT_FAMILIES)
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping
    public ResponseEntity<CustomApiResponse<List<ProductFamilySummaryResponse>>> getAllFamilies() {
        return ResponseEntity.ok(CustomApiResponse.success("Product families retrieved", productFamilyService.getAllFamilies()));
    }

    @RequiresFeature(PlanFeature.PRODUCT_FAMILIES)
    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/{id}/available-uoms")
    public ResponseEntity<CustomApiResponse<AvailableUomsResponse>> getAvailableUoms(@PathVariable Long id) {
        return ResponseEntity.ok(CustomApiResponse.success("Available UOMs retrieved", productFamilyService.getAvailableUoms(id)));
    }
}
