package com.app.repository;

import com.app.model.WalkInCustomer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface WalkInCustomerRepository extends JpaRepository<WalkInCustomer, Long> {
}
