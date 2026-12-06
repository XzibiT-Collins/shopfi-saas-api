package com.app.repository;

import com.app.enums.FeatureAudience;
import com.app.enums.FeatureFlagKey;
import com.app.model.FeatureFlag;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface FeatureFlagRepository extends JpaRepository<FeatureFlag, Long> {
    Optional<FeatureFlag> findByFeatureKeyAndAudience(FeatureFlagKey featureKey, FeatureAudience audience);

    List<FeatureFlag> findAllByFeatureKeyOrderByAudienceAsc(FeatureFlagKey featureKey);
}
