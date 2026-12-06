package com.app.dto.cart_item.request;

import jakarta.validation.constraints.NotNull;

public record CartItemRequest(
        @NotNull
        Long productId,
        @NotNull
        Integer quantity
) {}
