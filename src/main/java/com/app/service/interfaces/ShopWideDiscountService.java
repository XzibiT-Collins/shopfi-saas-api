package com.app.service.interfaces;

import com.app.dto.discount.request.ShopWideDiscountRequest;
import com.app.dto.discount.response.ShopWideDiscountResponse;

public interface ShopWideDiscountService {
    ShopWideDiscountResponse setShopWideDiscount(ShopWideDiscountRequest request);
    ShopWideDiscountResponse getCurrent();

    /** API-06: the discounts that are switched on and not over yet (in force now or scheduled), soonest start first. */
    java.util.List<ShopWideDiscountResponse> listNotEnded();
    void deactivate(Long id);

    /**
     * MEDIA-01: the discount in force right now (the one prices use) with only the shopper-safe fields, or empty when
     * none is in force. For the public storefront banner.
     */
    java.util.Optional<com.app.dto.discount.response.PublicShopDiscountResponse> getPublicCurrent();
}
