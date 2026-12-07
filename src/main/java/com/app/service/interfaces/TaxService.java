package com.app.service.interfaces;

import com.app.dto.tax.TaxCalculationResponse;
import com.app.dto.tax.TaxCalculationResult;
import com.app.dto.tax.request.TaxRequest;
import com.app.dto.tax.response.TaxAndDiscountCalculationResponse;
import com.app.dto.tax.response.TaxResponse;

import java.math.BigDecimal;
import java.util.List;

public interface TaxService {
    TaxResponse createTax(TaxRequest request);
    TaxResponse updateTax(Long id, TaxRequest request);
    /** @param ifMatch the tax's ETag from the last read ({@code null}: no check); stale: 409 {@code TAX_VERSION_CONFLICT} */
    TaxResponse updateTax(Long id, TaxRequest request, String ifMatch);
    TaxResponse getTaxById(Long id);
    List<TaxResponse> getAllTaxes();
    void deleteTax(Long id);

    TaxCalculationResult calculateTaxes(BigDecimal subtotal);

    TaxAndDiscountCalculationResponse calculateTaxesAtCheckout(BigDecimal subtotal, String couponCode);
}
