package com.app.service.interfaces;

import com.app.dto.cart.CartResponse;
import com.app.dto.cart_item.request.PopulateCartItemRequest;


public interface CartService {
    CartResponse getCart();
    void clearCart();
    CartResponse populateCartFromLocalStorage(PopulateCartItemRequest requestList);
}
