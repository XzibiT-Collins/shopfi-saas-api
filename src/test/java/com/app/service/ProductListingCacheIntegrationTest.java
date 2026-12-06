package com.app.service;

import com.app.dto.PageResponse;
import com.app.dto.product.response.ProductDetailsPageResponse;
import com.app.dto.product.response.PublicProductListing;
import com.app.enums.CurrencyCode;
import com.app.model.Category;
import com.app.model.Money;
import com.app.model.Product;
import com.app.support.AbstractPostgresIntegrationTest;
import com.app.repository.CategoryRepository;
import com.app.repository.ProductFamilyRepository;
import com.app.repository.ProductRepository;
import com.app.repository.ShopWideDiscountRepository;
import com.app.repository.UnitOfMeasureRepository;
import com.app.service.interfaces.InventoryManagementService;
import com.app.service.interfaces.ProductService;
import com.app.utils.AuthUserUtil;
import com.app.utils.CloudinaryFileUploadUtil;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class ProductListingCacheIntegrationTest extends AbstractPostgresIntegrationTest {

    @MockitoBean
    private ProductRepository productRepository;
    @MockitoBean
    private CategoryRepository categoryRepository;
    @MockitoBean
    private ProductFamilyRepository productFamilyRepository;
    @MockitoBean
    private UnitOfMeasureRepository unitOfMeasureRepository;
    @MockitoBean
    private AuthUserUtil authUserUtil;
    @MockitoBean
    private CloudinaryFileUploadUtil cloudinaryFileUploadUtil;
    @MockitoBean
    private BookkeepingService bookkeepingService;
    @MockitoBean
    private InventoryManagementService inventoryManagementService;
    @MockitoBean
    private ShopWideDiscountRepository shopWideDiscountRepository;

    @Autowired
    private ProductService productService;

    @Test
    void getProductListings_CachesRepeatedRequestsAndEvictsOnDelete() {
        Pageable pageable = PageRequest.of(0, 10);
        Product product = Product.builder()
                .id(1L)
                .name("Cached Perfume")
                .slug("cached-perfume")
                .shortDescription("Short")
                .price(new Money(new BigDecimal("100.00"), com.app.enums.CurrencyCode.GHS))
                .stockQuantity(5)
                .isActive(true)
                .isEnlisted(true)
                .build();

        Page<Product> productPage = new PageImpl<>(List.of(product), pageable, 1);
        when(productRepository.findAllByIsActiveTrueAndIsEnlistedTrue(pageable)).thenReturn(productPage);

        PageResponse<PublicProductListing> first = productService.getProductListings(pageable);
        PageResponse<PublicProductListing> second = productService.getProductListings(pageable);

        assertEquals(1, first.content().size());
        assertEquals(1, second.content().size());
        verify(productRepository, times(1)).findAllByIsActiveTrueAndIsEnlistedTrue(pageable);

        when(productRepository.findById(1L)).thenReturn(java.util.Optional.of(product));
        productService.deleteProduct(1L);

        PageResponse<PublicProductListing> third = productService.getProductListings(pageable);
        assertEquals(1, third.content().size());
        verify(productRepository, times(2)).findAllByIsActiveTrueAndIsEnlistedTrue(pageable);
        verify(productRepository).delete(product);
    }

    @Test
    void getFeaturedProducts_CachesRepeatedRequests() {
        Product product = Product.builder()
                .id(2L)
                .name("Featured Perfume")
                .slug("featured-perfume")
                .shortDescription("Short")
                .price(new Money(new BigDecimal("150.00"), CurrencyCode.GHS))
                .stockQuantity(5)
                .isActive(true)
                .isEnlisted(true)
                .isFeatured(true)
                .build();
        when(productRepository.findTop8ByIsActiveTrueAndIsEnlistedTrueAndIsFeaturedTrue())
                .thenReturn(List.of(product));

        List<PublicProductListing> first = productService.getFeaturedProducts();
        List<PublicProductListing> second = productService.getFeaturedProducts();

        assertEquals(1, first.size());
        assertEquals(1, second.size());
        verify(productRepository, times(1)).findTop8ByIsActiveTrueAndIsEnlistedTrueAndIsFeaturedTrue();
    }

    @Test
    void getProductDetailsPage_CachesDataAndHitsRepositoryOnce() {
        Product product = Product.builder()
                .id(3L)
                .name("Detail Perfume")
                .slug("detail-perfume")
                .shortDescription("Short")
                .description("Detailed")
                .price(new Money(new BigDecimal("175.00"), CurrencyCode.GHS))
                .stockQuantity(9)
                .isActive(true)
                .isEnlisted(true)
                .build();
        when(productRepository.findBySlugAndIsActiveTrueAndIsEnlistedTrue("detail-perfume"))
                .thenReturn(java.util.Optional.of(product));

        ProductDetailsPageResponse first = productService.getProductDetailsPage("detail-perfume");
        ProductDetailsPageResponse second = productService.getProductDetailsPage("detail-perfume");

        assertEquals("detail-perfume", first.slug());
        assertEquals("detail-perfume", second.slug());
        verify(productRepository, times(1)).findBySlugAndIsActiveTrueAndIsEnlistedTrue("detail-perfume");
    }
}
