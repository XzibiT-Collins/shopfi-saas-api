package com.app.catalog.media;

import com.app.dto.product.response.ProductImageResponse;
import com.app.exception.ApiCodeException;
import com.app.exception.BadRequestException;
import com.app.exception.ResourceNotFoundException;
import com.app.mapper.ProductMapper;
import com.app.model.ProductImage;
import com.app.repository.ProductImageRepository;
import com.app.repository.ProductRepository;
import com.app.seo.SeoText;
import com.app.service.CatalogCaches;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * MEDIA-01 (owner item 9): the additional images of a product, at most {@value #MAX_EXTRA_IMAGES}, after its main
 * image (which stays on the product row and is still set by add-product / update). Positions are 1..n, contiguous.
 *
 * <p>Every change runs under a row lock on the product, so the limit holds under concurrent requests. A new file is
 * validated (the main image's rules) and uploaded BEFORE the transaction (no connection held during the upload; the
 * limit and the 404s are checked once before the upload so a doomed request uploads nothing) and deleted again if the
 * write then fails; a replaced or removed image is deleted from storage after the commit. The tables are tenant
 * tables (schema per tenant), and an image id is always looked up together with its product id, so an id of another
 * product or another store is a 404.
 */
@Service
@RequiredArgsConstructor
public class ProductGallery {

    public static final int MAX_EXTRA_IMAGES = 4;
    public static final String GALLERY_FULL = "GALLERY_FULL";
    public static final String IMAGE_NOT_FOUND = "PRODUCT_IMAGE_NOT_FOUND";
    public static final String INVALID_IMAGE_ORDER = "INVALID_IMAGE_ORDER";
    static final String PRODUCT_NOT_FOUND = "Product not found";
    static final String SUBJECT = "Product image";

    private final ProductImageRepository images;
    private final ProductRepository products;
    private final CatalogImages catalogImages;
    private final PlatformTransactionManager transactionManager;

    /** Adds an image at the end (position n + 1). 409 GALLERY_FULL when the product already has 4. */
    @CacheEvict(cacheNames = {CatalogCaches.PUBLIC_LISTINGS, CatalogCaches.PUBLIC_FEATURED, CatalogCaches.PRODUCT_DETAILS}, allEntries = true)
    public List<ProductImageResponse> add(Long productId, MultipartFile file, String alt) {
        String cleanAlt = cleanAlt(alt);
        if (!CatalogImages.present(file)) {
            throw new BadRequestException("Product image is required");
        }
        if (!products.existsById(productId)) {
            throw new ResourceNotFoundException(PRODUCT_NOT_FOUND);
        }
        if (images.countByProductId(productId) >= MAX_EXTRA_IMAGES) {
            throw full();
        }
        StoredImage stored = catalogImages.upload(file, SUBJECT);
        return writing(stored, () -> {
            lock(productId);
            long count = images.countByProductId(productId);
            if (count >= MAX_EXTRA_IMAGES) {
                throw full(); // a concurrent add took the last slot after the pre-check
            }
            images.save(ProductImage.builder().productId(productId).url(stored.url()).publicId(stored.publicId())
                    .alt(cleanAlt).position((int) count + 1).build());
            images.flush();
            return current(productId);
        });
    }

    /**
     * Replaces the file and / or the alt text of one image; the position is kept. {@code alt}: absent keeps the stored
     * text, blank clears it; a new file sent without {@code alt} has no alt text (the old text described the old file).
     */
    @CacheEvict(cacheNames = {CatalogCaches.PUBLIC_LISTINGS, CatalogCaches.PUBLIC_FEATURED, CatalogCaches.PRODUCT_DETAILS}, allEntries = true)
    public List<ProductImageResponse> update(Long productId, Long imageId, MultipartFile file, String alt) {
        String cleanAlt = cleanAlt(alt);
        boolean newFile = CatalogImages.present(file);
        if (!newFile && alt == null) {
            throw new BadRequestException("Send a new image, alt text, or both.");
        }
        requireImage(productId, imageId);
        StoredImage stored = newFile ? catalogImages.upload(file, SUBJECT) : null;
        return writing(stored, () -> {
            lock(productId);
            ProductImage image = requireImage(productId, imageId);
            if (stored != null) {
                catalogImages.deleteAfterCommit(image.getPublicId());
                image.setUrl(stored.url());
                image.setPublicId(stored.publicId());
                image.setAlt(cleanAlt);
            } else if (!Objects.equals(image.getAlt(), cleanAlt)) {
                image.setAlt(cleanAlt);
            }
            images.saveAndFlush(image);
            return current(productId);
        });
    }

    /** Removes one image; the ones after it move up (positions stay 1..n). */
    @CacheEvict(cacheNames = {CatalogCaches.PUBLIC_LISTINGS, CatalogCaches.PUBLIC_FEATURED, CatalogCaches.PRODUCT_DETAILS}, allEntries = true)
    public List<ProductImageResponse> remove(Long productId, Long imageId) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            lock(productId);
            ProductImage image = requireImage(productId, imageId);
            images.delete(image);
            images.flush();
            renumber(images.findByProductIdOrderByPositionAsc(productId));
            catalogImages.deleteAfterCommit(image.getPublicId());
            return current(productId);
        });
    }

    /** Puts the images in the order of {@code imageIds}, which must name every image of the product exactly once. */
    @CacheEvict(cacheNames = {CatalogCaches.PUBLIC_LISTINGS, CatalogCaches.PUBLIC_FEATURED, CatalogCaches.PRODUCT_DETAILS}, allEntries = true)
    public List<ProductImageResponse> reorder(Long productId, List<Long> imageIds) {
        if (imageIds == null) {
            throw invalidOrder();
        }
        return new TransactionTemplate(transactionManager).execute(status -> {
            lock(productId);
            List<ProductImage> stored = images.findByProductIdOrderByPositionAsc(productId);
            if (imageIds.size() != stored.size() || imageIds.stream().anyMatch(Objects::isNull)
                    || !new HashSet<>(imageIds).equals(new HashSet<>(stored.stream().map(ProductImage::getId).toList()))) {
                throw invalidOrder();
            }
            List<ProductImage> ordered = new ArrayList<>();
            for (Long id : imageIds) {
                ordered.add(stored.stream().filter(i -> i.getId().equals(id)).findFirst().orElseThrow());
            }
            renumber(ordered);
            return current(productId);
        });
    }

    /** The storage keys of a product's images, for clean-up when the product is deleted. */
    public List<String> storageKeys(Long productId) {
        return images.findByProductIdOrderByPositionAsc(productId).stream()
                .map(ProductImage::getPublicId).filter(Objects::nonNull).toList();
    }

    // ------------------------------------------------------------------ helpers

    private List<ProductImageResponse> current(Long productId) {
        return ProductMapper.toImageResponses(images.findByProductIdOrderByPositionAsc(productId));
    }

    /** Positions 1..n in list order (the unique constraint is deferred to the commit, so swaps are fine). */
    private void renumber(List<ProductImage> ordered) {
        for (int i = 0; i < ordered.size(); i++) {
            ProductImage image = ordered.get(i);
            if (image.getPosition() != i + 1) {
                image.setPosition(i + 1);
                images.save(image);
            }
        }
        images.flush();
    }

    private <T> T writing(StoredImage uploaded, Supplier<T> work) {
        try {
            return new TransactionTemplate(transactionManager).execute(status -> work.get());
        } catch (RuntimeException e) {
            catalogImages.discard(uploaded);
            throw e;
        }
    }

    private void lock(Long productId) {
        images.lockProduct(productId).orElseThrow(() -> new ResourceNotFoundException(PRODUCT_NOT_FOUND));
    }

    private ProductImage requireImage(Long productId, Long imageId) {
        if (!products.existsById(productId)) {
            throw new ResourceNotFoundException(PRODUCT_NOT_FOUND);
        }
        return images.findByIdAndProductId(imageId, productId).orElseThrow(() ->
                new ApiCodeException(HttpStatus.NOT_FOUND, IMAGE_NOT_FOUND, "Product image not found"));
    }

    private static String cleanAlt(String alt) {
        String clean = SeoText.clean(alt);
        if (clean != null && clean.length() > SeoText.ALT_MAX) {
            throw new BadRequestException(SeoText.ALT_TOO_LONG);
        }
        return clean;
    }

    private static ApiCodeException full() {
        return new ApiCodeException(HttpStatus.CONFLICT, GALLERY_FULL,
                "A product can have at most " + MAX_EXTRA_IMAGES + " additional images; remove one first.",
                Map.of("max", MAX_EXTRA_IMAGES));
    }

    private static ApiCodeException invalidOrder() {
        return new ApiCodeException(HttpStatus.BAD_REQUEST, INVALID_IMAGE_ORDER,
                "imageIds must list every image of the product exactly once.");
    }
}
