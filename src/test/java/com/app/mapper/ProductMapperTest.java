package com.app.mapper;

import com.app.dto.product.response.ProductDetails;
import com.app.dto.product.response.ProductListing;
import com.app.enums.CurrencyCode;
import com.app.enums.DiscountSource;
import com.app.model.Category;
import com.app.model.Money;
import com.app.model.Product;
import com.app.pricing.EffectivePrice;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductMapperTest {

    private static EffectivePrice noSale(Product product) {
        BigDecimal amount = product.getPrice() != null && product.getPrice().getAmount() != null
                ? product.getPrice().getAmount().setScale(2, RoundingMode.HALF_EVEN)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN);
        CurrencyCode currency = product.getPrice() != null ? product.getPrice().getCurrencyCode() : null;
        return new EffectivePrice(amount, amount, currency, false, DiscountSource.NONE, null,
                BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN), null);
    }

    @Test
    void toProductListing_MapsCategoryAndStockFlags() {
        Category category = Category.builder().name("CAT").build();
        Product product = Product.builder()
                .id(1L)
                .name("P")
                .shortDescription("S")
                .imageUrl("U")
                .category(category)
                .price(new Money(BigDecimal.TEN, CurrencyCode.USD))
                .stockQuantity(10)
                .slug("p")
                .isActive(true)
                .isEnlisted(false)
                .build();

        ProductListing response = ProductMapper.toProductListing(product, noSale(product));

        assertEquals("CAT", response.categoryName());
        assertEquals(10, response.stockQuantity());
        assertFalse(response.isOutOfStock());
        assertFalse(response.isEnlisted());
    }

    @Test
    void toProductDetails_MapsSoldCountAndOutOfStockState() {
        Product product = Product.builder()
                .id(1L)
                .name("P")
                .description("D")
                .price(new Money(BigDecimal.TEN, CurrencyCode.USD))
                .costPrice(new Money(BigDecimal.ONE, CurrencyCode.USD))
                .stockQuantity(0)
                .soldCount(5)
                .isActive(true)
                .isEnlisted(true)
                .lowStockThreshold(2)
                .build();

        ProductDetails response = ProductMapper.toProductDetails(product, noSale(product));

        assertEquals(5, response.soldCount());
        assertTrue(response.isOutOfStock());
        assertTrue(response.isEnlisted());
    }

    @Test
    void toProductDetails_WithNullFields_ReturnsDefaults() {
        Product product = Product.builder()
                .id(null)
                .name("P")
                .build();

        ProductDetails response = ProductMapper.toProductDetails(product, noSale(product));

        assertNotNull(response);
        assertEquals(0L, response.productId());
        assertEquals(0, response.stockQuantity());
        assertEquals(0, response.soldCount());
        assertFalse(response.isActive());
        assertFalse(response.isEnlisted());
        assertFalse(response.isFeatured());
        assertEquals("0.00", response.sellingPrice());
    }
}
