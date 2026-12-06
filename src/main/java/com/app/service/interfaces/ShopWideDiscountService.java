package com.app.service.interfaces;

import com.app.dto.discount.request.ShopWideDiscountRequest;
import com.app.dto.discount.response.ShopWideDiscountResponse;

public interface ShopWideDiscountService {
    ShopWideDiscountResponse setShopWideDiscount(ShopWideDiscountRequest request);
    ShopWideDiscountResponse getCurrent();

    /** API-06: the discounts that are switched on and not over yet (in force now or scheduled), soonest start first. */
    java.util.List<ShopWideDiscountResponse> listNotEnded();
    void deactivate(Long id);
}
