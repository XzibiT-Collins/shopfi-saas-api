package com.app.config.brand;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * BRAND-01: the product name shown to people (e-mails, PDFs, sender name). It comes from ONE setting, env {@code APP_NAME}
 * (property {@code app.brand.name}); there is no default in code. A missing or blank value stops the application at startup
 * with {@link #MISSING}, so a deployment can never show a stale or placeholder name.
 */
@ConfigurationProperties(prefix = "app.brand")
public record BrandProperties(String name) {

    public static final String MISSING = "APP_NAME must be set: it is the product name shown to users (property app.brand.name)";

    public BrandProperties {
        if (name == null || name.isBlank()) {
            throw new IllegalStateException(MISSING);
        }
        name = name.strip();
    }
}
