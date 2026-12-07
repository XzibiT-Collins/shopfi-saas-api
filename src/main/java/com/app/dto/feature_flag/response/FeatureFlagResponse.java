package com.app.dto.feature_flag.response;

import com.app.enums.FeatureFlagKey;
import lombok.Builder;

@Builder
public record FeatureFlagResponse(
        FeatureFlagKey featureKey,
        String description,
        boolean adminEnabled,
        boolean frontDeskEnabled,
        boolean customerEnabled
) {
}
