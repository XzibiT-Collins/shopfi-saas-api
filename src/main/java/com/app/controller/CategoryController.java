package com.app.controller;

import com.app.dto.CustomApiResponse;
import com.app.dto.category.request.CategoryFormRequest;
import com.app.dto.category.request.CategoryRequest;
import com.app.dto.category.response.CategoryResponse;
import com.app.service.interfaces.CategoryService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Categories. MEDIA-01: create and update take JSON (as before; plus {@code imageAlt} / {@code removeImage}) or
 * multipart/form-data with an optional {@code image} part (docs/api/catalog.md#categories-media-01).
 */
@RestController
@RequestMapping("/api/v1/category")
@RequiredArgsConstructor
public class CategoryController {
    private final CategoryService categoryService;

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(value = "/add-category", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CustomApiResponse<CategoryResponse>> addCategory(@Valid @RequestBody CategoryRequest request){
        return ResponseEntity.ok().body(
                CustomApiResponse.success(categoryService.createCategory(request))
        );
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(value = "/add-category", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<CustomApiResponse<CategoryResponse>> addCategoryWithImage(@Valid @ModelAttribute CategoryFormRequest request){
        return ResponseEntity.ok().body(
                CustomApiResponse.success(categoryService.createCategory(request.fields(), request.image()))
        );
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(value = "/update/{categoryId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CustomApiResponse<CategoryResponse>> updateCategory(@PathVariable Long categoryId, @Valid @RequestBody CategoryRequest request){
        return ResponseEntity.ok().body(CustomApiResponse.success(categoryService.updateCategory(categoryId, request)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(value = "/update/{categoryId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<CustomApiResponse<CategoryResponse>> updateCategoryWithImage(@PathVariable Long categoryId,
                                                                                       @Valid @ModelAttribute CategoryFormRequest request){
        return ResponseEntity.ok().body(CustomApiResponse.success(
                categoryService.updateCategory(categoryId, request.fields(), request.image())));
    }

    @GetMapping("/all")
    public ResponseEntity<CustomApiResponse<List<CategoryResponse>>> getCategories(){
        return ResponseEntity.ok().body(CustomApiResponse.success(categoryService.getAllCategories()));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/{categoryId}")
    public ResponseEntity<CustomApiResponse<CategoryResponse>> getCategoryById(@PathVariable Long categoryId){
        return ResponseEntity.ok().body(CustomApiResponse.success(categoryService.getCategoryById(categoryId)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/delete/{categoryId}")
    public ResponseEntity<Void> deleteCategory(@PathVariable Long categoryId){
        categoryService.deleteCategory(categoryId);
        return ResponseEntity.noContent().build();
    }
}
