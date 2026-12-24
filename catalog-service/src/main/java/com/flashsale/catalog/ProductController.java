package com.flashsale.catalog;

import com.flashsale.common.ValidId;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Reads only the catalog's own table. It must never call inventory, so that browsing survives when inventory does not. */
@RestController
class ProductController {

    record Product(String productId, int stock, Instant updatedAt) {
    }

    record StoreProducts(String storeId, List<Product> products) {
    }

    private final JdbcClient jdbc;

    ProductController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/stores/{storeId}/products")
    StoreProducts products(@PathVariable @ValidId String storeId) {
        var products = jdbc.sql("""
                        SELECT product_id, stock, updated_at
                        FROM product_view
                        WHERE store_id = :storeId
                        ORDER BY product_id
                        """)
                .param("storeId", storeId)
                .query((row, n) -> new Product(row.getString("product_id"), row.getInt("stock"),
                        row.getTimestamp("updated_at").toInstant()))
                .list();
        return new StoreProducts(storeId, products);
    }
}
