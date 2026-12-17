package com.app.service.interfaces;

import com.app.dto.category.request.CategoryRequest;
import com.app.dto.category.response.CategoryResponse;

import java.util.List;

public interface CategoryService {
    CategoryResponse createCategory(CategoryRequest request);
    /** MEDIA-01: with an optional image part (null or empty = none). */
    CategoryResponse createCategory(CategoryRequest request, org.springframework.web.multipart.MultipartFile image);
    CategoryResponse getCategoryById(Long categoryId);
    List<CategoryResponse> getAllCategories();
    CategoryResponse updateCategory(Long categoryId, CategoryRequest request);
    /** MEDIA-01: with an optional image part that replaces the current image (null or empty = keep). */
    CategoryResponse updateCategory(Long categoryId, CategoryRequest request, org.springframework.web.multipart.MultipartFile image);
    void deleteCategory(Long categoryId);
}
