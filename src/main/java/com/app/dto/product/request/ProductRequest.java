package com.app.dto.product.request;

import com.app.enums.CurrencyCode;
import jakarta.annotation.Nullable;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import com.app.seo.SeoText;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;

public record ProductRequest(
        @NotBlank(message = "Product name is required") String productName,
        String productDescription,
        String shortDescription,
        @Nullable String brand,
        @Nullable String size,
        @NotNull CurrencyCode currency,
        @NotNull @DecimalMin(value = "0.00", message = "Selling price must not be negative") BigDecimal sellingPrice,
        @NotNull @DecimalMin(value = "0.00", message = "Cost price must not be negative") BigDecimal costPrice,
        @Min(value = 0, message = "Low stock threshold must not be negative") Integer lowStockThreshold,
        @Nullable Long categoryId,
        @Nullable Long familyId,
        @Nullable String uomCode, // Admin selects "EA", "BOX", etc.
        @Nullable @Min(value = 1, message = "Conversion factor must be at least 1") Integer conversionFactor,
        Boolean isNewProduct, // Toggle: New Product (true) or Add Variant (false)
        Boolean isActive,
        Boolean isEnlisted,
        Boolean isFeatured,
        @Nullable MultipartFile productImage,
        // SEO-01: optional; on update an ABSENT value keeps the stored one and a blank one clears it (cleaned by SeoText)
        @Nullable @Size(max = SeoText.TITLE_MAX, message = SeoText.TITLE_TOO_LONG) String seoTitle,
        @Nullable @Size(max = SeoText.DESCRIPTION_MAX, message = SeoText.DESCRIPTION_TOO_LONG) String seoDescription,
        @Nullable @Size(max = SeoText.ALT_MAX, message = SeoText.ALT_TOO_LONG) String imageAlt,
        // BARCODE-01: optional; on update an ABSENT value keeps the stored one and a blank one clears it. Normalised and
        // validated by ProductBarcode (400 BARCODE_INVALID), unique per store (409 BARCODE_IN_USE).
        @Nullable String barcode
) {
    /** The request without the SEO-01 fields (all absent). */
    public ProductRequest(String productName, String productDescription, String shortDescription, String brand, String size,
                          CurrencyCode currency, BigDecimal sellingPrice, BigDecimal costPrice, Integer lowStockThreshold,
                          Long categoryId, Long familyId, String uomCode, Integer conversionFactor, Boolean isNewProduct,
                          Boolean isActive, Boolean isEnlisted, Boolean isFeatured, MultipartFile productImage) {
        this(productName, productDescription, shortDescription, brand, size, currency, sellingPrice, costPrice,
                lowStockThreshold, categoryId, familyId, uomCode, conversionFactor, isNewProduct, isActive, isEnlisted,
                isFeatured, productImage, null, null, null, null);
    }

    /** The request without the BARCODE-01 field (absent). */
    public ProductRequest(String productName, String productDescription, String shortDescription, String brand, String size,
                          CurrencyCode currency, BigDecimal sellingPrice, BigDecimal costPrice, Integer lowStockThreshold,
                          Long categoryId, Long familyId, String uomCode, Integer conversionFactor, Boolean isNewProduct,
                          Boolean isActive, Boolean isEnlisted, Boolean isFeatured, MultipartFile productImage,
                          String seoTitle, String seoDescription, String imageAlt) {
        this(productName, productDescription, shortDescription, brand, size, currency, sellingPrice, costPrice,
                lowStockThreshold, categoryId, familyId, uomCode, conversionFactor, isNewProduct, isActive, isEnlisted,
                isFeatured, productImage, seoTitle, seoDescription, imageAlt, null);
    }
}
