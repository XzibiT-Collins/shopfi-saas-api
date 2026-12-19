package com.app.theme;

import java.util.Map;

/**
 * Optional image parts of a PUT: {@code logo}, {@code background}, {@code image.<sectionId>} (hero) and
 * {@code favicon} (FAVICON-01).
 */
public record ThemeUploads(BrandingFile logo, BrandingFile background, Map<String, BrandingFile> sectionImages,
                           BrandingFile favicon) {

    public static final ThemeUploads NONE = new ThemeUploads(null, null, Map.of(), null);

    public ThemeUploads {
        sectionImages = sectionImages == null ? Map.of() : Map.copyOf(sectionImages);
    }

    /** Without a favicon part. */
    public ThemeUploads(BrandingFile logo, BrandingFile background, Map<String, BrandingFile> sectionImages) {
        this(logo, background, sectionImages, null);
    }

    public boolean isEmpty() {
        return logo == null && background == null && sectionImages.isEmpty() && favicon == null;
    }
}
