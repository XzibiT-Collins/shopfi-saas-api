package com.app.config;

import com.app.enums.FeatureAudience;
import com.app.enums.FeatureFlagKey;
import com.app.model.FeatureFlag;
import com.app.repository.FeatureFlagRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Seeds feature flags (all disabled by default). Idempotent; invoked per-tenant by
 * {@link TenantSeeder} under an active {@code TenantContext} (no longer a boot-time runner).
 */
@Component
@RequiredArgsConstructor
public class FeatureFlagSeeder {
    private final FeatureFlagRepository featureFlagRepository;

    public void seed() {
        for (FeatureFlagKey featureKey : FeatureFlagKey.values()) {
            for (FeatureAudience audience : FeatureAudience.values()) {
                featureFlagRepository.findByFeatureKeyAndAudience(featureKey, audience)
                        .orElseGet(() -> featureFlagRepository.save(FeatureFlag.builder()
                                .featureKey(featureKey)
                                .audience(audience)
                                .enabled(false)
                                .build()));
            }
        }
    }
}
