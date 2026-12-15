package com.app.repository;

import com.app.model.StoreSettings;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface StoreSettingsRepository extends JpaRepository<StoreSettings, Long> {

    /** Singleton settings row per tenant schema. */
    Optional<StoreSettings> findTopByOrderByIdAsc();

    /**
     * SEO-01: the SEO columns of the singleton row (tenant V52). Native, and deliberately NOT mapped on the entity: the
     * theme writer saves the whole entity, so a mapped copy would write back a stale SEO text (and an SEO save would bump
     * the theme's optimistic-lock version / ETag).
     */
    @org.springframework.data.jpa.repository.Query(value = "SELECT seo_title AS seoTitle, seo_description AS seoDescription "
            + "FROM store_settings ORDER BY id LIMIT 1", nativeQuery = true)
    Optional<com.app.seo.StoreSeoRow> findSeo();

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query(value = "UPDATE store_settings SET seo_title = :title, seo_description = :description "
            + "WHERE id = (SELECT min(id) FROM store_settings)", nativeQuery = true)
    int updateSeo(@org.springframework.data.repository.query.Param("title") String title,
                  @org.springframework.data.repository.query.Param("description") String description);
}
