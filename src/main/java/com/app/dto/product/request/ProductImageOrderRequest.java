package com.app.dto.product.request;

import jakarta.validation.constraints.NotNull;

import java.util.List;

/** MEDIA-01: the new order of a product's additional images: every image id of the product exactly once. */
public record ProductImageOrderRequest(@NotNull List<Long> imageIds) {
}
