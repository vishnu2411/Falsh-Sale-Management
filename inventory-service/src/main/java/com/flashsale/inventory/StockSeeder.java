package com.flashsale.inventory;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Sets a product's stock at a store, discarding what was there. For test set-up only. */
@Component
class StockSeeder {

    private final JdbcClient jdbc;
    private final StockTable stock;

    StockSeeder(JdbcClient jdbc, StockTable stock) {
        this.jdbc = jdbc;
        this.stock = stock;
    }

    @Transactional
    public void seed(ProductKey product, int units) {
        var counts = stock.reset(product, units);
        // The reset already dropped the held units. Ending these stops a later confirm, release or expiry
        // from moving units that belong to the new stock.
        jdbc.sql("""
                        UPDATE reservation SET status = 'RELEASED', ended_at = now()
                        WHERE store_id = :storeId AND product_id = :productId AND status = 'HELD'
                        """)
                .param("storeId", product.storeId())
                .param("productId", product.productId())
                .update();
        stock.announce(product, counts, "seeded");
    }
}
