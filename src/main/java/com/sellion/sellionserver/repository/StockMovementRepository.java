package com.sellion.sellionserver.repository;

import com.sellion.sellionserver.entity.StockMovement;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface StockMovementRepository extends JpaRepository<StockMovement, Long> {
    java.util.List findAllByProductNameOrderByTimestampDesc(String productName);
    boolean existsByProductNameAndTypeAndReasonContaining(String productName, String type, String reasonPart);


}
