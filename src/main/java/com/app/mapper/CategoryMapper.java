package com.app.mapper;

import com.app.dto.category.response.CategoryResponse;
import com.app.model.Category;

/** MEDIA-01: the one mapping of a category to its response (admin and public), image included. */
public final class CategoryMapper {

    private CategoryMapper() {
    }

    public static CategoryResponse toResponse(Category category) {
        return CategoryResponse.builder()
                .categoryId(category.getId())
                .categoryName(category.getName())
                .description(category.getDescription())
                .slug(category.getSlug())
                .imageUrl(category.getImageUrl())
                .imageAlt(category.getImageAlt())
                .build();
    }
}
