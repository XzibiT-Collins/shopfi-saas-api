package com.app.dto.category.request;

import com.app.catalog.CategoryNames;
import com.app.seo.SeoText;
import jakarta.annotation.Nullable;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.multipart.MultipartFile;

/**
 * MEDIA-01: category create / update as multipart/form-data, the same fields as {@link CategoryRequest} plus the
 * optional {@code image} part (PNG, JPEG or WebP, at most 5 MB). On update a new image replaces the old one; a new
 * image sent without {@code imageAlt} has no alt text.
 */
public record CategoryFormRequest(
        @NotNull @NotBlank @Size(max = CategoryNames.MAX_LENGTH, message = CategoryNames.TOO_LONG) String categoryName,
        @NotNull @NotBlank String description,
        @Nullable @Size(max = SeoText.ALT_MAX, message = SeoText.ALT_TOO_LONG) String imageAlt,
        @Nullable Boolean removeImage,
        @Nullable MultipartFile image
) {
    public CategoryRequest fields() {
        return new CategoryRequest(categoryName, description, imageAlt, removeImage);
    }
}
