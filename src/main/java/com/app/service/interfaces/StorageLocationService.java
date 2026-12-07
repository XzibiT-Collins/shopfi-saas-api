package com.app.service.interfaces;

import com.app.dto.inventory.request.LocationDefaultsRequest;
import com.app.dto.inventory.request.StorageLocationRequest;
import com.app.dto.inventory.response.StorageLocationResponse;

import java.util.List;

public interface StorageLocationService {
    StorageLocationResponse create(StorageLocationRequest request);

    StorageLocationResponse update(Long id, StorageLocationRequest request);

    List<StorageLocationResponse> list();

    StorageLocationResponse get(Long id);

    StorageLocationResponse updateDefaults(Long id, LocationDefaultsRequest request);
}
