package com.app.service.interfaces;

import com.app.enums.InventoryReferenceType;
import com.app.enums.StockTransferType;
import com.app.model.Product;
import com.app.model.StockTransfer;
import com.app.model.StorageLocation;
import com.app.model.User;

/**
 * Single writer of the physical location ledger ({@code LocationStock} + {@code StockTransfer}).
 * The FIFO cost engine remains the source of truth for global stock; this ledger only records
 * where units physically sit. Missing location configuration must never fail the calling
 * inventory operation — the convenience methods log and skip instead.
 */
public interface LocationLedgerSync {

    void applyDelta(Product product, StorageLocation location, int delta, StockTransferType type,
                    InventoryReferenceType referenceType, String referenceId, String note, User movedBy);

    void increaseAtDefaultReceiving(Product product, int quantity, StockTransferType type,
                                    InventoryReferenceType referenceType, String referenceId, String note);

    void deductForWalkInSale(Product product, int quantity, String referenceId, String note);

    /**
     * Deducts at the e-commerce fulfilment source.
     * @return the location deducted from; empty when none is configured (nothing was deducted)
     */
    java.util.Optional<StorageLocation> deductForEcommerceSale(Product product, int quantity, String referenceId, String note);

    /** Puts units of a cancelled paid e-commerce order back at the e-commerce fulfilment source (reverse of the sale deduction). */
    void returnForEcommerceSale(Product product, int quantity, String referenceId, String note);

    /** ORD-02: puts units of an e-commerce order back at the location they were deducted from (SALE_RETURN). */
    void returnToLocation(Product product, StorageLocation location, int quantity, String referenceId, String note);

    void deductAtDefaultReceiving(Product product, int quantity, InventoryReferenceType referenceType,
                                  String referenceId, String note);

    StockTransfer transfer(Product product, StorageLocation from, StorageLocation to, int quantity, String note, User movedBy);
}
