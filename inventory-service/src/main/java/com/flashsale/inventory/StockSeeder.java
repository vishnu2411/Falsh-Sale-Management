package com.flashsale.inventory;

import com.flashsale.common.Outbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Sets a product's stock at a store, discarding what was there. For test set-up only. */
@Component
class StockSeeder {

    static final String STOCK_TOPIC = "inventory.stock.v1";

    record StockChanged(String storeId, String productId, int initial, int available, int held, int sold,
                        long version, String reason) {
    }

    private final JdbcClient jdbc;
    private final Outbox outbox;

    StockSeeder(JdbcClient jdbc, Outbox outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    @Transactional
    public void seed(String storeId, String productId, int units) {
        // The version keeps rising when a product is seeded again. Starting over at 1 would make
        // the catalog treat the new stock as older than what it already has.
        long version = jdbc.sql("""
                        INSERT INTO stock (store_id, product_id, initial, available, held, sold, version)
                        VALUES (:storeId, :productId, :units, :units, 0, 0, 1)
                        ON CONFLICT (store_id, product_id) DO UPDATE
                        SET initial = excluded.initial, available = excluded.available, held = 0, sold = 0,
                            version = stock.version + 1
                        RETURNING version
                        """)
                .param("storeId", storeId)
                .param("productId", productId)
                .param("units", units)
                .query(Long.class)
                .single();
        outbox.add(STOCK_TOPIC, storeId + ":" + productId, "StockChanged", 1,
                new StockChanged(storeId, productId, units, units, 0, 0, version, "seeded"));
    }
}
