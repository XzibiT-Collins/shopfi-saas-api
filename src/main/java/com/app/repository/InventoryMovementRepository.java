package com.app.repository;

import com.app.enums.CurrencyCode;
import com.app.enums.InventoryReferenceType;
import com.app.model.InventoryMovement;
import com.app.projection.SaleReferenceAmount;
import com.app.projection.SalesTotals;
import com.app.projection.SoldProductAggregate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface InventoryMovementRepository extends JpaRepository<InventoryMovement, Long> {
    /** API-RD-03 AC3: every movement of one sale (walk-in restore reads its SALE and RETURN rows). */
    List<InventoryMovement> findByReferenceTypeAndReferenceIdOrderByIdAsc(InventoryReferenceType referenceType, String referenceId);

    List<InventoryMovement> findByProductIdOrderByCreatedAtDescIdDesc(Long productId);

    // ---- Items-sold report ------------------------------------------------

    @Query(value = """
            select p.id as productId, p.name as productName, p.sku as sku,
                   p.imageUrl as imageUrl,
                   sum(m.quantity) as quantitySold,
                   sum(m.quantity * m.unitSellingPrice) as totalAmount,
                   p.stockQuantity as remainingStock,
                   p.lowStockThreshold as lowStockThreshold
            from InventoryMovement m join m.product p
            where m.movementType = com.app.enums.InventoryMovementType.SALE
              and m.referenceType in :refTypes
              and m.createdAt between :start and :end
              and not exists (select 1 from Order o where m.referenceType = com.app.enums.InventoryReferenceType.ORDER
                              and o.orderNumber = m.referenceId
                              and o.deliveryStatus in (com.app.enums.OrderProcessingStatus.CANCELLED, com.app.enums.OrderProcessingStatus.RETURNED))
              and not exists (select 1 from WalkInOrder w where m.referenceType = com.app.enums.InventoryReferenceType.WALK_IN_ORDER
                              and w.orderNumber = m.referenceId
                              and w.status in (com.app.enums.WalkInOrderStatus.CANCELLED, com.app.enums.WalkInOrderStatus.REFUNDED))
            group by p.id, p.name, p.sku, p.imageUrl, p.stockQuantity
            order by sum(m.quantity * m.unitSellingPrice) desc""",
            countQuery = """
            select count(distinct p.id)
            from InventoryMovement m join m.product p
            where m.movementType = com.app.enums.InventoryMovementType.SALE
              and m.referenceType in :refTypes
              and m.createdAt between :start and :end
              and not exists (select 1 from Order o where m.referenceType = com.app.enums.InventoryReferenceType.ORDER
                              and o.orderNumber = m.referenceId
                              and o.deliveryStatus in (com.app.enums.OrderProcessingStatus.CANCELLED, com.app.enums.OrderProcessingStatus.RETURNED))
              and not exists (select 1 from WalkInOrder w where m.referenceType = com.app.enums.InventoryReferenceType.WALK_IN_ORDER
                              and w.orderNumber = m.referenceId
                              and w.status in (com.app.enums.WalkInOrderStatus.CANCELLED, com.app.enums.WalkInOrderStatus.REFUNDED))""")
    Page<SoldProductAggregate> findSoldProductAggregates(@Param("refTypes") List<InventoryReferenceType> refTypes,
                                                         @Param("start") LocalDateTime start,
                                                         @Param("end") LocalDateTime end,
                                                         Pageable pageable);

    @Query("""
            select coalesce(sum(m.quantity), 0) as totalQuantity,
                   coalesce(sum(m.quantity * m.unitSellingPrice), 0) as totalAmount
            from InventoryMovement m
            where m.movementType = com.app.enums.InventoryMovementType.SALE
              and m.referenceType in :refTypes
              and m.createdAt between :start and :end
              and not exists (select 1 from Order o where m.referenceType = com.app.enums.InventoryReferenceType.ORDER
                              and o.orderNumber = m.referenceId
                              and o.deliveryStatus in (com.app.enums.OrderProcessingStatus.CANCELLED, com.app.enums.OrderProcessingStatus.RETURNED))
              and not exists (select 1 from WalkInOrder w where m.referenceType = com.app.enums.InventoryReferenceType.WALK_IN_ORDER
                              and w.orderNumber = m.referenceId
                              and w.status in (com.app.enums.WalkInOrderStatus.CANCELLED, com.app.enums.WalkInOrderStatus.REFUNDED))""")
    SalesTotals sumSales(@Param("refTypes") List<InventoryReferenceType> refTypes,
                         @Param("start") LocalDateTime start,
                         @Param("end") LocalDateTime end);

    @Query("""
            select coalesce(sum(m.quantity), 0) as totalQuantity,
                   coalesce(sum(m.quantity * m.unitSellingPrice), 0) as totalAmount
            from InventoryMovement m
            where m.movementType = com.app.enums.InventoryMovementType.SALE
              and m.product.id = :productId
              and m.referenceType in :refTypes
              and m.createdAt between :start and :end
              and not exists (select 1 from Order o where m.referenceType = com.app.enums.InventoryReferenceType.ORDER
                              and o.orderNumber = m.referenceId
                              and o.deliveryStatus in (com.app.enums.OrderProcessingStatus.CANCELLED, com.app.enums.OrderProcessingStatus.RETURNED))
              and not exists (select 1 from WalkInOrder w where m.referenceType = com.app.enums.InventoryReferenceType.WALK_IN_ORDER
                              and w.orderNumber = m.referenceId
                              and w.status in (com.app.enums.WalkInOrderStatus.CANCELLED, com.app.enums.WalkInOrderStatus.REFUNDED))""")
    SalesTotals sumSalesForProduct(@Param("productId") Long productId,
                                   @Param("refTypes") List<InventoryReferenceType> refTypes,
                                   @Param("start") LocalDateTime start,
                                   @Param("end") LocalDateTime end);

    @Query("""
            select m.referenceType as referenceType, m.referenceId as referenceId,
                   sum(m.quantity * m.unitSellingPrice) as amount
            from InventoryMovement m
            where m.movementType = com.app.enums.InventoryMovementType.SALE
              and m.product.id = :productId
              and m.referenceType in :refTypes
              and m.createdAt between :start and :end
              and not exists (select 1 from Order o where m.referenceType = com.app.enums.InventoryReferenceType.ORDER
                              and o.orderNumber = m.referenceId
                              and o.deliveryStatus in (com.app.enums.OrderProcessingStatus.CANCELLED, com.app.enums.OrderProcessingStatus.RETURNED))
              and not exists (select 1 from WalkInOrder w where m.referenceType = com.app.enums.InventoryReferenceType.WALK_IN_ORDER
                              and w.orderNumber = m.referenceId
                              and w.status in (com.app.enums.WalkInOrderStatus.CANCELLED, com.app.enums.WalkInOrderStatus.REFUNDED))
            group by m.referenceType, m.referenceId""")
    List<SaleReferenceAmount> sumSaleAmountsByReference(@Param("productId") Long productId,
                                                        @Param("refTypes") List<InventoryReferenceType> refTypes,
                                                        @Param("start") LocalDateTime start,
                                                        @Param("end") LocalDateTime end);

    @Query("""
            select distinct m.currencyCode
            from InventoryMovement m
            where m.movementType = com.app.enums.InventoryMovementType.SALE
              and m.referenceType in :refTypes
              and m.createdAt between :start and :end
              and not exists (select 1 from Order o where m.referenceType = com.app.enums.InventoryReferenceType.ORDER
                              and o.orderNumber = m.referenceId
                              and o.deliveryStatus in (com.app.enums.OrderProcessingStatus.CANCELLED, com.app.enums.OrderProcessingStatus.RETURNED))
              and not exists (select 1 from WalkInOrder w where m.referenceType = com.app.enums.InventoryReferenceType.WALK_IN_ORDER
                              and w.orderNumber = m.referenceId
                              and w.status in (com.app.enums.WalkInOrderStatus.CANCELLED, com.app.enums.WalkInOrderStatus.REFUNDED))""")
    List<CurrencyCode> findSaleCurrencies(@Param("refTypes") List<InventoryReferenceType> refTypes,
                                          @Param("start") LocalDateTime start,
                                          @Param("end") LocalDateTime end);
}
