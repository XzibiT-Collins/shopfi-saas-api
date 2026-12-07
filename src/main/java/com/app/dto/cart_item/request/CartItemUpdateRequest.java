package com.app.dto.cart_item.request;

import jakarta.validation.constraints.NotNull;

public record CartItemUpdateRequest(
        @NotNull
        Integer quantity
) {}
