package com.app.catalog;

import com.app.exception.BadRequestException;
import com.app.seo.SeoText;

/**
 * MEDIA-01: category names are stored as the owner typed them (they used to be forced to UPPER CASE): one line,
 * control and invisible format characters removed, every whitespace run collapsed to one space, trimmed (the
 * {@link SeoText#clean} rule). Uniqueness is case-insensitive ("Shoes" and "SHOES" are the same category): checked by
 * the service (409 CATEGORY_NAME_TAKEN) and by the unique index {@value #UNIQUE_INDEX} of tenant V54.
 */
public final class CategoryNames {

    public static final int MAX_LENGTH = 255;
    public static final String TOO_LONG = "Category name must be at most " + MAX_LENGTH + " characters";
    public static final String NAME_TAKEN = "CATEGORY_NAME_TAKEN";
    public static final String NAME_TAKEN_MESSAGE = "A category with this name already exists.";
    public static final String UNIQUE_INDEX = "uq_categories_name_lower";

    private CategoryNames() {
    }

    /** The stored form of {@code raw}; 400 when nothing visible is left. */
    public static String normalise(String raw) {
        String name = SeoText.clean(raw);
        if (name == null) {
            throw new BadRequestException("Category name is required");
        }
        if (name.length() > MAX_LENGTH) {
            throw new BadRequestException(TOO_LONG);
        }
        return name;
    }
}
