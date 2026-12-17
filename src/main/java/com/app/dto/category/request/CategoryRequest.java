package com.app.dto.category.request;

import com.app.catalog.CategoryNames;
import com.app.seo.SeoText;
import jakarta.annotation.Nullable;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Category create / update as JSON. MEDIA-01: {@code imageAlt} (absent keeps the stored alt text, blank clears it) and
 * {@code removeImage} (true removes the image). A new image can only be sent as multipart ({@link CategoryFormRequest}).
 */
public record CategoryRequest(
        @NotNull @NotBlank @Size(max = CategoryNames.MAX_LENGTH, message = CategoryNames.TOO_LONG) String categoryName,
        @NotNull @NotBlank String description,
        @Nullable @Size(max = SeoText.ALT_MAX, message = SeoText.ALT_TOO_LONG) String imageAlt,
        @Nullable Boolean removeImage
) {
    /** The request without the MEDIA-01 fields. */
    public CategoryRequest(String categoryName, String description) {
        this(categoryName, description, null, null);
    }
}
