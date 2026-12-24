package com.flashsale.inventory;

import com.flashsale.common.Outbox;
import com.flashsale.common.Topics;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Every statement that touches the stock table. Each changes the counts and raises the version in one update, and
 * holds the row's lock until the caller's transaction ends.
 */
@Component
class StockTable {

    private static final String COUNTS = " RETURNING initial, available, held, sold, version";

    record Counts(int initial, int available, int held, int sold, long version) {
    }

    private record StockChanged(String storeId, String productId, int initial, int available, int held, int sold,
                                long version, String reason) {
    }

    private final JdbcClient jdbc;
    private final Outbox outbox;
    private final SoldOut soldOut;

    StockTable(JdbcClient jdbc, Outbox outbox, SoldOut soldOut) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.soldOut = soldOut;
    }

    /** Replaces the counts. The version keeps rising, or the catalog would take the new stock for old news. */
    Counts reset(ProductKey product, int units) {
        soldOut.clearAfterCommit(product);
        return change("""
                INSERT INTO stock (store_id, product_id, initial, available, held, sold, version)
                VALUES (:storeId, :productId, :units, :units, 0, 0, 1)
                ON CONFLICT (store_id, product_id) DO UPDATE
                SET initial = excluded.initial, available = excluded.available, held = 0, sold = 0,
                    version = stock.version + 1""", product, units).orElseThrow();
    }

    /**
     * Holds units if enough are left. The check and the change are one statement. If another buyer has the row locked,
     * PostgreSQL waits, then checks again against the new count, so two buyers cannot take the same unit.
     */
    Optional<Counts> hold(ProductKey product, int units) {
        return change("""
                UPDATE stock SET available = available - :units, held = held + :units, version = version + 1
                WHERE store_id = :storeId AND product_id = :productId AND available >= :units""", product, units);
    }

    Counts sellHeld(ProductKey product, int units) {
        return change("""
                UPDATE stock SET held = held - :units, sold = sold + :units, version = version + 1
                WHERE store_id = :storeId AND product_id = :productId""", product, units).orElseThrow();
    }

    /** Sells units that nobody holds, if enough are left. */
    Optional<Counts> sellAvailable(ProductKey product, int units) {
        return change("""
                UPDATE stock SET available = available - :units, sold = sold + :units, version = version + 1
                WHERE store_id = :storeId AND product_id = :productId AND available >= :units""", product, units);
    }

    Counts putBackHeld(ProductKey product, int units) {
        soldOut.clearAfterCommit(product);
        return change("""
                UPDATE stock SET held = held - :units, available = available + :units, version = version + 1
                WHERE store_id = :storeId AND product_id = :productId""", product, units).orElseThrow();
    }

    /** Taken before any reservation is changed, so that every transaction locks in the same order. */
    void lock(ProductKey product) {
        jdbc.sql("SELECT 1 FROM stock WHERE store_id = :storeId AND product_id = :productId FOR UPDATE")
                .param("storeId", product.storeId())
                .param("productId", product.productId())
                .query(Integer.class).single();
    }

    boolean exists(ProductKey product) {
        return jdbc.sql("SELECT 1 FROM stock WHERE store_id = :storeId AND product_id = :productId")
                .param("storeId", product.storeId())
                .param("productId", product.productId())
                .query(Integer.class).optional().isPresent();
    }

    void announce(ProductKey product, Counts now, String reason) {
        outbox.add(Topics.STOCK, product.eventKey(), "StockChanged", 1, new StockChanged(product.storeId(), product.productId(),
                now.initial(), now.available(), now.held(), now.sold(), now.version(), reason));
    }

    private Optional<Counts> change(String sql, ProductKey product, int units) {
        return jdbc.sql(sql + COUNTS)
                .param("storeId", product.storeId())
                .param("productId", product.productId())
                .param("units", units)
                .query(Counts.class).optional();
    }
}
