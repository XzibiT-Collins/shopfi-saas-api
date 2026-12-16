package com.app.seo;

import com.app.repository.StoreSettingsRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** SEO-01: the owner's store-level SEO text in the tenant's singleton {@code store_settings} row (tenant V52). */
@Service
public class StoreSeoSettingsService {

    private final StoreSettingsRepository settings;

    public StoreSeoSettingsService(StoreSettingsRepository settings) {
        this.settings = settings;
    }

    @Transactional(readOnly = true)
    public StoreSeoSettings get() {
        return settings.findSeo().map(r -> new StoreSeoSettings(r.getSeoTitle(), r.getSeoDescription()))
                .orElse(new StoreSeoSettings(null, null));
    }

    /** Cleans both fields (blank clears) and saves them; answers what is stored now. */
    @Transactional
    public StoreSeoSettings save(StoreSeoSettings request) {
        String title = SeoText.clean(request.seoTitle());
        String description = SeoText.clean(request.seoDescription());
        if (settings.updateSeo(title, description) != 1) {
            throw new IllegalStateException("store settings row missing");
        }
        return new StoreSeoSettings(title, description);
    }
}
