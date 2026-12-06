package com.app.service;

import com.app.platform.plan.PlanFeature;
import com.app.entitlement.EntitlementService;
import com.app.dto.product.response.AvailableUomsResponse;
import com.app.dto.product.response.ProductFamilySummaryResponse;
import com.app.dto.product.response.UnitOfMeasureResponse;
import com.app.exception.ResourceNotFoundException;
import com.app.mapper.ProductFamilyMapper;
import com.app.model.ProductFamily;
import com.app.repository.ProductFamilyRepository;
import com.app.repository.ProductRepository;
import com.app.repository.UnitOfMeasureRepository;
import com.app.service.interfaces.ProductFamilyService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ProductFamilyServiceImpl implements ProductFamilyService {
    private final EntitlementService entitlementService;
    private final ProductFamilyRepository familyRepository;
    private final ProductRepository productRepository;
    private final UnitOfMeasureRepository unitOfMeasureRepository;

    @Override
    public List<ProductFamilySummaryResponse> getAllFamilies() {
        entitlementService.requireRoute(PlanFeature.PRODUCT_FAMILIES); // PLAN-02
        return familyRepository.findAllWithBaseUnit().stream()
                .map(ProductFamilyMapper::toSummary)
                .toList();
    }

    @Override
    public AvailableUomsResponse getAvailableUoms(Long familyId) {
        entitlementService.requireRoute(PlanFeature.PRODUCT_FAMILIES); // PLAN-02
        ProductFamily family = familyRepository.findWithBaseUnitById(familyId)
                .orElseThrow(() -> new ResourceNotFoundException("Product family not found."));

        Set<String> takenUoms = productRepository.findByFamily(family).stream()
                .map(product -> product.getUnitOfMeasure().getCode())
                .collect(Collectors.toSet());

        List<UnitOfMeasureResponse> availableUoms = unitOfMeasureRepository.findAll().stream()
                .filter(unitOfMeasure -> !takenUoms.contains(unitOfMeasure.getCode()))
                .map(ProductFamilyMapper::toResponse)
                .toList();

        BigDecimal baseUnitCost = family.getBaseUnit() != null && family.getBaseUnit().getCostPrice() != null
                ? family.getBaseUnit().getCostPrice().getAmount()
                : BigDecimal.ZERO;

        return new AvailableUomsResponse(
                family.getFamilyCode(),
                baseUnitCost,
                availableUoms,
                takenUoms
        );
    }
}
