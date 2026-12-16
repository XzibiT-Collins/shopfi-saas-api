package com.app.dto.product.response;

import java.io.Serializable;

/**
 * MEDIA-01: one additional product image, as the admin and the storefront see it. {@code position} is 1..4 (display
 * order after the main image); {@code alt} is null when not set (the storefront then falls back to the product name).
 */
public record ProductImageResponse(Long imageId, String url, String alt, int position) implements Serializable {
    private static final long serialVersionUID = 1L;
}
