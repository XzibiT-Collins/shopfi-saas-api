package com.app.dto.category.response;

import lombok.Builder;

/** MEDIA-01: {@code imageUrl} / {@code imageAlt} are null when the category has no image / no alt text. */
@Builder
public record CategoryResponse(
        Long categoryId,
        String categoryName,
        String description,
        String slug,
        String imageUrl,
        String imageAlt
){}
