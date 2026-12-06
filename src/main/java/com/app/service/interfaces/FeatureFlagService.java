package com.app.service.interfaces;

import com.app.dto.feature_flag.request.FeatureFlagUpdateRequest;
import com.app.dto.feature_flag.response.FeatureFlagResponse;
import com.app.enums.FeatureFlagKey;
import com.app.enums.UserRole;

import java.util.List;

public interface FeatureFlagService {
    boolean isEnabled(FeatureFlagKey featureKey, UserRole role);

    List<FeatureFlagResponse> getAllFlags();

    FeatureFlagResponse getFlag(FeatureFlagKey featureKey);

    FeatureFlagResponse updateFlag(FeatureFlagKey featureKey, FeatureFlagUpdateRequest request);
}
