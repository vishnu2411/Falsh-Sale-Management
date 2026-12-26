package com.flashsale.catalog;

import com.flashsale.common.ProductKey;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;

/** Every statement that touches the catalog's own copy of stock. */
@Component
class ProductView {

    record Product(String productId, int stock, Instant updatedAt) {
    }

    record Update(ProductKey product, int stock, long version, Instant at) {
    }

    private final JdbcClient jdbc;

    ProductView(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Product> products(String storeId) {
        return jdbc.sql("""
                        SELECT product_id, stock, updated_at
                        FROM product_view
                        WHERE store_id = :storeId
                        ORDER BY product_id
                        """)
                .param("storeId", storeId)
                .query((row, n) -> new Product(row.getString("product_id"), row.getInt("stock"),
                        row.getTimestamp("updated_at").toInstant()))
                .list();
    }

    /**
     * Saves the newest update for each product in one statement. The version check is what makes repeated and late
     * events harmless, so there is no need to remember which events were seen.
     */
    void apply(Collection<Update> updates) {
        // One statement may not touch the same row twice.
        var newest = new HashMap<ProductKey, Update>();
        for (var update : updates) {
            newest.merge(update.product(), update,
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
                .param("stores", column("text", rows, row -> row.product().storeId()))
                .param("products", column("text", rows, row -> row.product().productId()))
                .param("stocks", column("int4", rows, Update::stock))
                .param("versions", column("int8", rows, Update::version))
                .param("times", column("text", rows, row -> row.at().toString()))
                .update();
    }

    private static SqlArrayValue column(String type, Collection<Update> rows, Function<Update, Object> value) {
        return new SqlArrayValue(type, rows.stream().map(value).toArray());
    }

    /** Lets any event overwrite any row, so that a replay repairs wrong rows. Shoppers keep seeing the old ones. */
    int distrustEverything() {
        return jdbc.sql("UPDATE product_view SET version = 0").update();
    }
}
