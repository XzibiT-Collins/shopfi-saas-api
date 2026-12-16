package com.app.repository;

import com.app.model.Category;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface CategoryRepository extends JpaRepository<Category, Long> {
    /** Existence check for theme references (THEME-02): which of {@code ids} exist in the current tenant. */
    @org.springframework.data.jpa.repository.Query("select c.id from Category c where c.id in :ids")
    java.util.List<Long> findExistingIds(@org.springframework.data.repository.query.Param("ids") java.util.Collection<Long> ids);

    boolean existsByName(String categoryName);

    /** SEO-01: categories that show at least one ACTIVE and LISTED product, as sitemap rows (by id). */
    @org.springframework.data.jpa.repository.Query(
            "select new com.app.seo.SitemapEntry(c.slug, coalesce(c.updatedAt, c.createdAt)) from Category c "
                    + "where exists (select 1 from Product p where p.category = c and p.isActive = true and p.isEnlisted = true) "
                    + "order by c.id")
    java.util.List<com.app.seo.SitemapEntry> findSitemapEntries();
}
