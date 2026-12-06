package com.app.service.interfaces;

import com.app.dto.inventory.request.StockTransferRequest;
import com.app.dto.inventory.response.StockTransferResponse;
import org.springframework.data.domain.Page;

public interface StockTransferService {
    StockTransferResponse transfer(StockTransferRequest request);

    Page<StockTransferResponse> history(Long productId, Long locationId, int page, int size);
}
