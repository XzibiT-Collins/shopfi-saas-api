package com.app.controller;

import com.app.platform.plan.PlanFeature;
import com.app.entitlement.RequiresFeature;
import com.app.dto.CustomApiResponse;
import com.app.dto.PageResponse;
import com.app.dto.coupon.request.CouponRequest;
import com.app.dto.coupon.response.CouponDetailResponse;
import com.app.dto.coupon.response.CouponListResponse;
import com.app.service.interfaces.CouponService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/coupon")
@RequiredArgsConstructor
public class CouponController {
    private final CouponService couponService;

    @RequiresFeature(value = PlanFeature.MAX_ACTIVE_COUPONS, mode = RequiresFeature.Mode.LIMIT)
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/add-coupon")
    public ResponseEntity<CustomApiResponse<CouponDetailResponse>> createCoupon(@Valid @RequestBody CouponRequest request){
        return ResponseEntity.ok().body(
                CustomApiResponse.success(couponService.createCoupon(request))
        );
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/{couponId}")
    public ResponseEntity<CustomApiResponse<CouponDetailResponse>> getCouponById(@PathVariable Long couponId){
        return ResponseEntity.ok().body(
                CustomApiResponse.success(couponService.getCouponById(couponId))
        );
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/all")
    public ResponseEntity<CustomApiResponse<PageResponse<CouponListResponse>>> getAll(Pageable pageable){
        return ResponseEntity.ok().body(
                CustomApiResponse.success(couponService.getAllCoupons(pageable))
        );
    }

    @RequiresFeature(value = PlanFeature.MAX_ACTIVE_COUPONS, mode = RequiresFeature.Mode.LIMIT)
    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/{couponId}")
    public ResponseEntity<CustomApiResponse<CouponDetailResponse>> updateCoupon(
            @PathVariable Long couponId, @Valid @RequestBody CouponRequest request){
        return ResponseEntity.ok().body(
                CustomApiResponse.success(couponService.updateCoupon(couponId, request))
        );
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/{couponId}/deactivate")
    public ResponseEntity<CustomApiResponse<CouponDetailResponse>> deactivateCoupon(@PathVariable Long couponId){
        return ResponseEntity.ok().body(
                CustomApiResponse.success(couponService.deactivateCoupon(couponId))
        );
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/{couponId}")
    public ResponseEntity<Void> deleteCoupon(@PathVariable Long couponId){
        couponService.deleteCoupon(couponId);
        return ResponseEntity.noContent().build();
    }
}
