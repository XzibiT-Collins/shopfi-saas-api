package com.app.service;

import com.app.catalog.CategoryNames;
import com.app.catalog.media.CatalogImages;
import com.app.catalog.media.StoredImage;
import com.app.dto.category.request.CategoryRequest;
import com.app.dto.category.response.CategoryResponse;
import com.app.exception.BadRequestException;
import com.app.exception.DuplicateResourceException;
import com.app.exception.ResourceNotFoundException;
import com.app.model.Category;
import com.app.repository.CategoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Category service, incl. MEDIA-01: names as entered, case-insensitive uniqueness, the optional image. */
@ExtendWith(MockitoExtension.class)
class CategoryServiceImplTest {

    @Mock
    private CategoryRepository categoryRepository;
    @Mock
    private CatalogImages catalogImages;
    @Mock
    private PlatformTransactionManager transactionManager;

    private CategoryServiceImpl categoryService;

    private Category testCategory;
    private CategoryRequest categoryRequest;
    private final MockMultipartFile png = new MockMultipartFile("image", "a.png", "image/png", new byte[]{1, 2, 3});

    @BeforeEach
    void setUp() {
        categoryService = new CategoryServiceImpl(categoryRepository, catalogImages, transactionManager);
        testCategory = Category.builder()
                .id(1L)
                .name("Fragrance")
                .description("All fragrances")
                .slug("fragrance")
                .build();

        categoryRequest = new CategoryRequest("  Fragrance   Oils ", "All fragrances");
    }

    private Category savedCopy() {
        ArgumentCaptor<Category> c = ArgumentCaptor.forClass(Category.class);
        verify(categoryRepository).save(c.capture());
        return c.getValue();
    }

    @Test
    void createCategory_storesTheNameAsEntered_trimmedAndCollapsed_notUpperCased() {
        when(categoryRepository.existsByNameIgnoreCase("Fragrance Oils")).thenReturn(false);
        when(categoryRepository.save(any(Category.class))).thenAnswer(inv -> inv.getArgument(0));

        CategoryResponse result = categoryService.createCategory(categoryRequest);

        assertEquals("Fragrance Oils", result.categoryName());
        assertEquals("fragrance-oils", result.slug());
        assertNull(result.imageUrl());
        assertEquals("Fragrance Oils", savedCopy().getName());
        verifyNoInteractions(catalogImages);
    }

    @Test
    void createCategory_nameTakenInAnotherCase_is409_andNothingIsUploaded() {
        when(categoryRepository.existsByNameIgnoreCase("Fragrance Oils")).thenReturn(true);

        DuplicateResourceException e = assertThrows(DuplicateResourceException.class,
                () -> categoryService.createCategory(categoryRequest, png));
        assertEquals(CategoryNames.NAME_TAKEN, e.getCode());
        verify(categoryRepository, never()).save(any());
        verifyNoInteractions(catalogImages);
    }

    @Test
    void createCategory_withImage_uploadsThenStoresUrlKeyAndCleanAlt() {
        when(categoryRepository.existsByNameIgnoreCase(anyString())).thenReturn(false);
        when(catalogImages.upload(png, "Category image")).thenReturn(new StoredImage("https://img/x.png", "images/x"));
        when(categoryRepository.save(any(Category.class))).thenAnswer(inv -> inv.getArgument(0));

        CategoryResponse r = categoryService.createCategory(
                new CategoryRequest("Oils", "d", "  Bottles \n of oil ", null), png);

        assertEquals("https://img/x.png", r.imageUrl());
        assertEquals("Bottles of oil", r.imageAlt());
        assertEquals("images/x", savedCopy().getImagePublicId());
    }

    @Test
    void createCategory_whenTheWriteFails_theNewUploadIsDiscarded() {
        when(categoryRepository.existsByNameIgnoreCase(anyString())).thenReturn(false);
        StoredImage stored = new StoredImage("https://img/x.png", "images/x");
        when(catalogImages.upload(any(), anyString())).thenReturn(stored);
        when(categoryRepository.save(any(Category.class))).thenThrow(new IllegalStateException("db down"));

        assertThrows(IllegalStateException.class, () -> categoryService.createCategory(categoryRequest, png));
        verify(catalogImages).discard(stored);
    }

    @Test
    void createCategory_imageAndRemoveImageTogether_is400() {
        when(categoryRepository.existsByNameIgnoreCase(anyString())).thenReturn(false);
        assertThrows(BadRequestException.class,
                () -> categoryService.createCategory(new CategoryRequest("Oils", "d", null, true), png));
        verifyNoInteractions(catalogImages);
    }

    @Test
    void createCategory_nameOfOnlyInvisibleCharacters_is400() {
        assertThrows(BadRequestException.class,
                () -> categoryService.createCategory(new CategoryRequest("​​", "d")));
    }

    @Test
    void getCategoryById_Success() {
        testCategory.setImageUrl("https://img/c.png");
        testCategory.setImageAlt("alt");
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(testCategory));

        CategoryResponse result = categoryService.getCategoryById(1L);

        assertEquals(1L, result.categoryId());
        assertEquals("https://img/c.png", result.imageUrl());
        assertEquals("alt", result.imageAlt());
    }

    @Test
    void getCategoryById_Failure_NullId() {
        assertThrows(BadRequestException.class, () -> categoryService.getCategoryById(null));
    }

    @Test
    void getCategoryById_Failure_NotFound() {
        when(categoryRepository.findById(1L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> categoryService.getCategoryById(1L));
    }

    @Test
    void getAllCategories_Success() {
        when(categoryRepository.findAll()).thenReturn(List.of(testCategory));

        List<CategoryResponse> result = categoryService.getAllCategories();

        assertEquals(1, result.size());
        assertEquals("Fragrance", result.get(0).categoryName());
    }

    @Test
    void updateCategory_rename_checksOtherRowsCaseInsensitively_andKeepsTheCase() {
        when(categoryRepository.existsById(1L)).thenReturn(true);
        when(categoryRepository.existsByNameIgnoreCaseAndIdNot("New name", 1L)).thenReturn(false);
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(testCategory));
        when(categoryRepository.save(any(Category.class))).thenAnswer(inv -> inv.getArgument(0));

        CategoryResponse result = categoryService.updateCategory(1L, new CategoryRequest("New  name", "All fragrances"));

        assertEquals("New name", result.categoryName());
        assertEquals("new-name", result.slug());
    }

    @Test
    void updateCategory_renameToAnotherCategorysNameInAnotherCase_is409() {
        when(categoryRepository.existsById(1L)).thenReturn(true);
        when(categoryRepository.existsByNameIgnoreCaseAndIdNot("SHOES", 1L)).thenReturn(true);

        DuplicateResourceException e = assertThrows(DuplicateResourceException.class,
                () -> categoryService.updateCategory(1L, new CategoryRequest("SHOES", "d"), png));
        assertEquals(CategoryNames.NAME_TAKEN, e.getCode());
        verifyNoInteractions(catalogImages);
    }

    @Test
    void updateCategory_ownNameInAnotherCase_isARename_notAConflict() {
        when(categoryRepository.existsById(1L)).thenReturn(true);
        when(categoryRepository.existsByNameIgnoreCaseAndIdNot("FRAGRANCE", 1L)).thenReturn(false);
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(testCategory));
        when(categoryRepository.save(any(Category.class))).thenAnswer(inv -> inv.getArgument(0));

        assertEquals("FRAGRANCE", categoryService.updateCategory(1L, new CategoryRequest("FRAGRANCE", "All fragrances")).categoryName());
    }

    @Test
    void updateCategory_NoChanges_savesNothing() {
        when(categoryRepository.existsById(1L)).thenReturn(true);
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(testCategory));

        categoryService.updateCategory(1L, new CategoryRequest("Fragrance", "All fragrances"));

        verify(categoryRepository, never()).save(any(Category.class));
    }

    @Test
    void updateCategory_unknownId_is404_beforeAnyUpload() {
        when(categoryRepository.existsById(9L)).thenReturn(false);
        assertThrows(ResourceNotFoundException.class, () -> categoryService.updateCategory(9L, categoryRequest, png));
        verifyNoInteractions(catalogImages);
    }

    @Test
    void updateCategory_newImage_replacesAndDeletesTheOldOneAfterCommit_andDropsTheOldAlt() {
        testCategory.setImageUrl("https://img/old.png");
        testCategory.setImagePublicId("images/old");
        testCategory.setImageAlt("old alt");
        when(categoryRepository.existsById(1L)).thenReturn(true);
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(testCategory));
        when(catalogImages.upload(png, "Category image")).thenReturn(new StoredImage("https://img/new.png", "images/new"));
        when(categoryRepository.save(any(Category.class))).thenAnswer(inv -> inv.getArgument(0));

        CategoryResponse r = categoryService.updateCategory(1L, new CategoryRequest("Fragrance", "All fragrances"), png);

        assertEquals("https://img/new.png", r.imageUrl());
        assertNull(r.imageAlt());
        verify(catalogImages).deleteAfterCommit("images/old");
        verify(catalogImages, never()).discard(any());
    }

    @Test
    void updateCategory_removeImage_clearsAllThreeColumns_andDeletesTheFileAfterCommit() {
        testCategory.setImageUrl("https://img/old.png");
        testCategory.setImagePublicId("images/old");
        testCategory.setImageAlt("old alt");
        when(categoryRepository.existsById(1L)).thenReturn(true);
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(testCategory));
        when(categoryRepository.save(any(Category.class))).thenAnswer(inv -> inv.getArgument(0));

        CategoryResponse r = categoryService.updateCategory(1L, new CategoryRequest("Fragrance", "All fragrances", null, true));

        assertNull(r.imageUrl());
        assertNull(r.imageAlt());
        assertNull(testCategory.getImagePublicId());
        verify(catalogImages).deleteAfterCommit("images/old");
    }

    @Test
    void updateCategory_altOnly_absentKeeps_blankClears_valueReplaces() {
        testCategory.setImageUrl("https://img/old.png");
        testCategory.setImageAlt("old alt");
        when(categoryRepository.existsById(1L)).thenReturn(true);
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(testCategory));
        lenient().when(categoryRepository.save(any(Category.class))).thenAnswer(inv -> inv.getArgument(0));

        assertEquals("old alt", categoryService.updateCategory(1L, new CategoryRequest("Fragrance", "All fragrances")).imageAlt());
        assertEquals("new alt", categoryService.updateCategory(1L, new CategoryRequest("Fragrance", "All fragrances", "new alt", null)).imageAlt());
        assertNull(categoryService.updateCategory(1L, new CategoryRequest("Fragrance", "All fragrances", "  ", null)).imageAlt());
        assertEquals("https://img/old.png", testCategory.getImageUrl());
        verify(catalogImages, never()).deleteAfterCommit(anyString());
    }

    @Test
    void deleteCategory_deletesTheRowAndItsImageAfterCommit() {
        testCategory.setImagePublicId("images/c");
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(testCategory));

        categoryService.deleteCategory(1L);

        verify(categoryRepository).delete(testCategory);
        verify(catalogImages).deleteAfterCommit("images/c");
    }

    @Test
    void deleteCategory_unknownId_isANoOp() {
        when(categoryRepository.findById(anyLong())).thenReturn(Optional.empty());
        categoryService.deleteCategory(5L);
        verify(categoryRepository, never()).delete(any());
        verify(catalogImages, never()).deleteAfterCommit(eq("x"));
    }
}
