package com.flashsale.catalog;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;

/** Writes the catalog's own copy of stock. */
@Component
class ProductView {

    record Update(String storeId, String productId, int stock, long version, Instant at) {
    }

    private record Key(String storeId, String productId) {
    }

    private final JdbcClient jdbc;

    ProductView(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Saves the newest update for each product in one statement. The version check is what makes repeated and late
     * events harmless, so there is no need to remember which events were seen.
     */
    void apply(Collection<Update> updates) {
        // One statement may not touch the same row twice.
        var newest = new HashMap<Key, Update>();
        for (var update : updates) {
            newest.merge(new Key(update.storeId(), update.productId()), update,
                    (a, b) -> a.version() >= b.version() ? a : b);
        }
        if (newest.isEmpty()) {
            return;
        }
        var rows = newest.values();
        jdbc.sql("""
                        INSERT INTO product_view (store_id, product_id, stock, version, updated_at)
                        SELECT * FROM unnest(:stores, :products, :stocks, :versions, :times::timestamptz[])
                        ORDER BY 1, 2
                        ON CONFLICT (store_id, product_id) DO UPDATE
                        SET stock = excluded.stock, version = excluded.version, updated_at = excluded.updated_at
                        WHERE product_view.version < excluded.version
                        """)
                .param("stores", new SqlArrayValue("text", rows.stream().map(Update::storeId).toArray()))
                .param("products", new SqlArrayValue("text", rows.stream().map(Update::productId).toArray()))
                .param("stocks", new SqlArrayValue("int4", rows.stream().map(Update::stock).toArray()))
                .param("versions", new SqlArrayValue("int8", rows.stream().map(Update::version).toArray()))
                .param("times", new SqlArrayValue("text", rows.stream().map(row -> row.at().toString()).toArray()))
                .update();
    }

    /** Lets any event overwrite any row, so that a replay repairs wrong rows. Shoppers keep seeing the old ones. */
    int distrustEverything() {
        return jdbc.sql("UPDATE product_view SET version = 0").update();
    }
}
