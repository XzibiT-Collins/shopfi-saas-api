package com.app.repository;

import com.app.model.StockConversion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface StockConversionRepository extends JpaRepository<StockConversion, Long> {
    Optional<StockConversion> findByConversionNumber(String conversionNumber);
}
