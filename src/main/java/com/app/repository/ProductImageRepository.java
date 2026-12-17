package com.app.repository;

import com.app.model.ProductImage;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** MEDIA-01: the extra images of a product (tenant table product_images, so tenant-scoped by the schema). */
public interface ProductImageRepository extends JpaRepository<ProductImage, Long> {

    List<ProductImage> findByProductIdOrderByPositionAsc(Long productId);

    List<ProductImage> findByProductIdIn(Collection<Long> productIds);

    Optional<ProductImage> findByIdAndProductId(Long id, Long productId);

    /**
     * Locks the product row (FOR NO KEY UPDATE: inserts of image rows referencing it still go through) for the rest of
     * the transaction, so two gallery changes of one product run one after the other; empty when it does not exist.
     */
    @org.springframework.data.jpa.repository.Query(value = "SELECT id FROM products WHERE id = :productId FOR NO KEY UPDATE",
            nativeQuery = true)
    Optional<Long> lockProduct(@org.springframework.data.repository.query.Param("productId") Long productId);

    long countByProductId(Long productId);
}
