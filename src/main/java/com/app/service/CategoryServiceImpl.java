package com.app.service;

import com.app.catalog.CategoryNames;
import com.app.catalog.media.CatalogImages;
import com.app.catalog.media.StoredImage;
import com.app.dto.category.request.CategoryRequest;
import com.app.dto.category.response.CategoryResponse;
import com.app.exception.BadRequestException;
import com.app.exception.DuplicateResourceException;
import com.app.exception.ResourceNotFoundException;
import com.app.mapper.CategoryMapper;
import com.app.model.Category;
import com.app.repository.CategoryRepository;
import com.app.seo.SeoText;
import com.app.service.interfaces.CategoryService;
import com.app.utils.DbErrorDetails;
import com.app.utils.SlugGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Categories. MEDIA-01: names are stored as entered ({@link CategoryNames}), unique case-insensitively (409
 * CATEGORY_NAME_TAKEN, also on a rename), and a category may have one image. The image is validated and uploaded
 * BEFORE the writing transaction (no connection is held during the upload); if the write then fails the new upload is
 * deleted again, and an image that was replaced or removed is deleted from storage only after the commit.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CategoryServiceImpl implements CategoryService {
    private final CategoryRepository categoryRepository;
    private final CatalogImages catalogImages;
    private final PlatformTransactionManager transactionManager;
    private static final String CATEGORY_NOT_FOUND = "Category not found";
    private static final String INVALID_CATEGORY_ID = "Invalid request, please provide a category ID.";
    static final String IMAGE_SUBJECT = "Category image";

    @Override
    public CategoryResponse createCategory(CategoryRequest request) {
        return createCategory(request, null);
    }

    /**
     * Not cache-evicting: a new category has no products, so no cached public product DTO names it (the public
     * category list itself is not cached).
     */
    @Override
    public CategoryResponse createCategory(CategoryRequest request, MultipartFile image) {
        String name = CategoryNames.normalise(request.categoryName());
        requireNameFree(name, null);
        boolean withImage = CatalogImages.present(image);
        if (withImage && Boolean.TRUE.equals(request.removeImage())) {
            throw new BadRequestException("Send either an image or removeImage, not both.");
        }
        StoredImage uploaded = withImage ? catalogImages.upload(image, IMAGE_SUBJECT) : null;
        try {
            return new TransactionTemplate(transactionManager).execute(status -> {
                Category newCategory = Category.builder()
                        .name(name)
                        .description(request.description())
                        .slug(SlugGenerator.generateNormalSlug(name))
                        .build();
                if (uploaded != null) {
                    newCategory.setImageUrl(uploaded.url());
                    newCategory.setImagePublicId(uploaded.publicId());
                    newCategory.setImageAlt(SeoText.clean(request.imageAlt()));
                }
                return CategoryMapper.toResponse(categoryRepository.save(newCategory));
            });
        } catch (RuntimeException e) {
            catalogImages.discard(uploaded);
            throw translateNameClash(e);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public CategoryResponse getCategoryById(Long categoryId) {
        if(categoryId == null){
            throw new BadRequestException(INVALID_CATEGORY_ID);
        }
        Category category = categoryRepository.findById(categoryId).orElseThrow(()-> new ResourceNotFoundException(CATEGORY_NOT_FOUND));
        return CategoryMapper.toResponse(category);
    }

    @Override
    @Transactional(readOnly = true)
    public List<CategoryResponse> getAllCategories() {
        return categoryRepository.findAll().stream().map(CategoryMapper::toResponse).toList();
    }

    /** Same eviction as the 3-argument overload: a call through this one does not pass the proxy a second time. */
    @CacheEvict(cacheNames = {CatalogCaches.PUBLIC_LISTINGS, CatalogCaches.PUBLIC_FEATURED, CatalogCaches.PRODUCT_DETAILS}, allEntries = true)
    @Override
    public CategoryResponse updateCategory(Long categoryId, CategoryRequest request) {
        return updateCategory(categoryId, request, null);
    }

    /**
     * CAT-02: the public catalog caches hold DTOs that carry the category name, so a rename (or delete) evicts the same
     * three caches the product writes evict; otherwise the old name is served until the TTL runs out.
     */
    @CacheEvict(cacheNames = {CatalogCaches.PUBLIC_LISTINGS, CatalogCaches.PUBLIC_FEATURED, CatalogCaches.PRODUCT_DETAILS}, allEntries = true)
    @Override
    public CategoryResponse updateCategory(Long categoryId, CategoryRequest request, MultipartFile image) {
        if (!categoryRepository.existsById(categoryId)) {
            throw new ResourceNotFoundException(CATEGORY_NOT_FOUND);
        }
        String name = CategoryNames.normalise(request.categoryName());
        requireNameFree(name, categoryId);
        boolean withImage = CatalogImages.present(image);
        if (withImage && Boolean.TRUE.equals(request.removeImage())) {
            throw new BadRequestException("Send either an image or removeImage, not both.");
        }
        StoredImage uploaded = withImage ? catalogImages.upload(image, IMAGE_SUBJECT) : null;
        try {
            return new TransactionTemplate(transactionManager).execute(status -> {
                Category category = categoryRepository.findById(categoryId)
                        .orElseThrow(() -> new ResourceNotFoundException(CATEGORY_NOT_FOUND));
                boolean changed = false;
                if (!Objects.equals(category.getName(), name)) {
                    category.setName(name);
                    category.setSlug(SlugGenerator.generateNormalSlug(name));
                    changed = true;
                }
                if (!Objects.equals(category.getDescription(), request.description())) {
                    category.setDescription(request.description());
                    changed = true;
                }
                changed |= applyImage(category, request, uploaded);
                return CategoryMapper.toResponse(changed ? categoryRepository.save(category) : category);
            });
        } catch (RuntimeException e) {
            catalogImages.discard(uploaded);
            throw translateNameClash(e);
        }
    }

    /** New image replaces (old one deleted after commit); removeImage clears; imageAlt: absent keeps, blank clears. */
    private boolean applyImage(Category category, CategoryRequest request, StoredImage uploaded) {
        String alt = SeoText.clean(request.imageAlt());
        if (uploaded != null) {
            catalogImages.deleteAfterCommit(category.getImagePublicId());
            category.setImageUrl(uploaded.url());
            category.setImagePublicId(uploaded.publicId());
            category.setImageAlt(alt); // SEO-01 rule: the old alt text described the old picture
            return true;
        }
        if (Boolean.TRUE.equals(request.removeImage())) {
            boolean had = category.getImageUrl() != null || category.getImageAlt() != null;
            catalogImages.deleteAfterCommit(category.getImagePublicId());
            category.setImageUrl(null);
            category.setImagePublicId(null);
            category.setImageAlt(null);
            return had;
        }
        if (request.imageAlt() != null && !Objects.equals(category.getImageAlt(), alt)) {
            category.setImageAlt(alt);
            return true;
        }
        return false;
    }

    @CacheEvict(cacheNames = {CatalogCaches.PUBLIC_LISTINGS, CatalogCaches.PUBLIC_FEATURED, CatalogCaches.PRODUCT_DETAILS}, allEntries = true)
    @Override
    public void deleteCategory(Long categoryId) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                categoryRepository.findById(categoryId).ifPresent(category -> {
                    categoryRepository.delete(category);
                    categoryRepository.flush();
                    catalogImages.deleteAfterCommit(category.getImagePublicId());
                }));
    }

    // HELPER METHODS
    private void requireNameFree(String name, Long selfId) {
        boolean taken = selfId == null
                ? categoryRepository.existsByNameIgnoreCase(name)
                : categoryRepository.existsByNameIgnoreCaseAndIdNot(name, selfId);
        if (taken) {
            throw nameTaken();
        }
    }

    private static DuplicateResourceException nameTaken() {
        return new DuplicateResourceException(CategoryNames.NAME_TAKEN_MESSAGE, CategoryNames.NAME_TAKEN);
    }

    /** A concurrent save that took the same name loses on the unique index: the same 409 as the pre-check. */
    private static RuntimeException translateNameClash(RuntimeException e) {
        if (e instanceof DataIntegrityViolationException d) {
            DbErrorDetails details = DbErrorDetails.of(d);
            String constraint = details.constraint();
            if ("23505".equals(details.sqlState()) && constraint != null && CategoryNames.UNIQUE_INDEX.equals(
                    constraint.substring(constraint.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT))) {
                return nameTaken();
            }
        }
        return e;
    }
}
