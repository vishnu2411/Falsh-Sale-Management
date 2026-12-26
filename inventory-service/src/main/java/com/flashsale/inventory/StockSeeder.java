package com.flashsale.inventory;

import com.flashsale.common.ProductKey;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Sets a product's stock at a store, discarding what was there. For test set-up only. */
@Component
class StockSeeder {

    private final StockTable stock;
    private final ReservationTable reservations;
    private final InventoryEvents events;

    StockSeeder(StockTable stock, ReservationTable reservations, InventoryEvents events) {
        this.stock = stock;
        this.reservations = reservations;
        this.events = events;
    }

    @Transactional
    public void seed(ProductKey product, int units) {
        var counts = stock.reset(product, units);
        // The reset already dropped the held units. Ending these stops a later confirm, release or expiry
        // from moving units that belong to the new stock.
        reservations.releaseAll(product);
        events.stockChanged(product, counts, "seeded");
    }
}
