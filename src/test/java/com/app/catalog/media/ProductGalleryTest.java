package com.app.catalog.media;

import com.app.exception.ApiCodeException;
import com.app.exception.BadRequestException;
import com.app.repository.ProductImageRepository;
import com.app.repository.ProductRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** MEDIA-01: the gallery limit, the pre-checks before an upload and the clean-up of an upload whose write failed. */
@ExtendWith(MockitoExtension.class)
class ProductGalleryTest {

    @Mock ProductImageRepository images;
    @Mock ProductRepository products;
    @Mock CatalogImages catalogImages;
    @Mock PlatformTransactionManager tx;

    ProductGallery gallery;
    final MockMultipartFile png = new MockMultipartFile("image", "a.png", "image/png", new byte[]{1});

    @BeforeEach
    void setUp() {
        gallery = new ProductGallery(images, products, catalogImages, tx);
    }

    @Test
    void aFifthImageIs409GalleryFull_beforeAnyUpload() {
        when(products.existsById(7L)).thenReturn(true);
        when(images.countByProductId(7L)).thenReturn(4L);

        assertThatThrownBy(() -> gallery.add(7L, png, null)).isInstanceOfSatisfying(ApiCodeException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(e.getCode()).isEqualTo("GALLERY_FULL");
            assertThat(e.body()).containsEntry("max", 4);
        });
        verifyNoInteractions(catalogImages);
    }

    @Test
    void aConcurrentAddThatTookTheLastSlot_isAlso409_andTheUploadIsDeletedAgain() {
        when(products.existsById(7L)).thenReturn(true);
        when(images.countByProductId(7L)).thenReturn(3L, 4L); // pre-check sees 3, the locked re-count sees 4
        StoredImage stored = new StoredImage("https://img/x", "images/x");
        when(catalogImages.upload(png, "Product image")).thenReturn(stored);
        when(images.lockProduct(7L)).thenReturn(Optional.of(7L));

        assertThatThrownBy(() -> gallery.add(7L, png, null)).isInstanceOfSatisfying(ApiCodeException.class,
                e -> assertThat(e.getCode()).isEqualTo("GALLERY_FULL"));
        verify(catalogImages).discard(stored);
        verify(images, never()).save(any());
    }

    @Test
    void noFile_is400_andAnUnknownProductIs404_beforeAnyUpload() {
        assertThatThrownBy(() -> gallery.add(7L, null, "x")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> gallery.add(7L, new MockMultipartFile("image", new byte[0]), "x")).isInstanceOf(BadRequestException.class);
        when(products.existsById(8L)).thenReturn(false);
        assertThatThrownBy(() -> gallery.add(8L, png, null)).isInstanceOf(com.app.exception.ResourceNotFoundException.class);
        verify(catalogImages, never()).upload(any(), anyString());
    }

    @Test
    void altOver150AfterCleaningIs400() {
        assertThatThrownBy(() -> gallery.add(7L, png, "a".repeat(151))).isInstanceOf(BadRequestException.class)
                .hasMessage("Image alt text must be at most 150 characters");
        verifyNoInteractions(catalogImages);
    }

    @Test
    void anUpdateWithNeitherFileNorAlt_is400() {
        assertThatThrownBy(() -> gallery.update(7L, 1L, null, null)).isInstanceOf(BadRequestException.class);
        verifyNoInteractions(catalogImages);
    }
}
