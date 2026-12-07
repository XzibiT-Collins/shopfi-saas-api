package com.app.service.interfaces;

import com.app.dto.cart_item.request.CartItemRequest;
import com.app.dto.cart_item.request.CartItemUpdateRequest;
import com.app.dto.cart_item.response.CartItemResponse;

public interface CartItemService {
    CartItemResponse addItemToCart(CartItemRequest request);
    CartItemResponse updateCartItem(Long cartItemId, CartItemUpdateRequest request);
    void removeCartItem(Long cartItemId);

}
