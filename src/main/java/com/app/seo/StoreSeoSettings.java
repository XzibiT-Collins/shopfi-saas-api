package com.app.seo;

import jakarta.validation.constraints.Size;

/**
 * SEO-01: the owner's store-level SEO text ({@code GET/PUT /api/v1/admin/store-seo}). Null or blank clears a field.
 * Limits are checked on the submitted text; it is then cleaned by {@link SeoText} before saving.
 */
public record StoreSeoSettings(
        @Size(max = SeoText.TITLE_MAX, message = SeoText.TITLE_TOO_LONG) String seoTitle,
        @Size(max = SeoText.DESCRIPTION_MAX, message = SeoText.DESCRIPTION_TOO_LONG) String seoDescription) {
}
