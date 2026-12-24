package com.flashsale.catalog;

import com.flashsale.common.EventErrors;
import com.flashsale.common.ValidId;
import java.time.Instant;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** Reads only the catalog's own copy. It must never call inventory, so that browsing survives when inventory does not. */
@RestController
class ProductController {

    record Product(String productId, int stock, Instant updatedAt) {
    }

    record StoreProducts(String storeId, List<Product> products) {
    }

    private final JdbcClient jdbc;
    private final ProductCache cache;
    private final JsonMapper json;

    ProductController(JdbcClient jdbc, ProductCache cache, JsonMapper json) {
        this.jdbc = jdbc;
        this.cache = cache;
        this.json = json;
    }

    /** X-Cache says where the list came from: hit, miss, or stale when the database is down. */
    @GetMapping("/api/stores/{storeId}/products")
    ResponseEntity<String> products(@PathVariable @ValidId String storeId) {
        var cached = cache.find(storeId);
        if (cached.fresh()) {
            return answer("hit", cached.list());
        }
        String list;
        try {
            list = json.writeValueAsString(read(storeId));
        } catch (RuntimeException e) {
            // An old list is more use to a shopper than an error. Reserving checks the real stock anyway.
            if (EventErrors.isOutage(e) && cached.list() != null) {
                return answer("stale", cached.list());
            }
            throw e;
        }
        cache.save(storeId, cached.change(), list);
        return answer("miss", list);
    }

    private static ResponseEntity<String> answer(String source, String list) {
        return ResponseEntity.ok().header("X-Cache", source).contentType(MediaType.APPLICATION_JSON).body(list);
    }

    private StoreProducts read(String storeId) {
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
