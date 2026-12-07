package com.app.service.interfaces;

import com.app.dto.product.response.AvailableUomsResponse;
import com.app.dto.product.response.ProductFamilySummaryResponse;

import java.util.List;

public interface ProductFamilyService {
    List<ProductFamilySummaryResponse> getAllFamilies();
    AvailableUomsResponse getAvailableUoms(Long familyId);
}
