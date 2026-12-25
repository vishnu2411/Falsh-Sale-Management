package com.flashsale.catalog;

import com.flashsale.common.EventErrors;
import com.flashsale.common.ValidId;
import io.micrometer.core.instrument.Metrics;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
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
    private final ConcurrentHashMap<String, CompletableFuture<String>> reading = new ConcurrentHashMap<>();
    // For when neither Redis nor the database answers. Only stores that exist are kept, so it cannot grow forever.
    private final ConcurrentHashMap<String, String> lastRead = new ConcurrentHashMap<>();

    ProductController(JdbcClient jdbc, ProductCache cache, JsonMapper json) {
        this.jdbc = jdbc;
        this.cache = cache;
        this.json = json;
    }

    /** X-Cache says where the list came from: hit, miss, or stale when the database cannot answer. */
    @GetMapping("/api/stores/{storeId}/products")
    ResponseEntity<String> products(@PathVariable @ValidId String storeId) {
        var cached = cache.find(storeId);
        if (cached.fresh()) {
            return answer("hit", cached.list());
        }
        try {
            return answer("miss", readOnce(storeId, cached.change()));
        } catch (RuntimeException e) {
            // An old list is more use to a shopper than an error. Reserving checks the real stock anyway.
            var old = cached.list() != null ? cached.list() : lastRead.get(storeId);
            if (EventErrors.isOutage(e) && old != null) {
                return answer("stale", old);
            }
            throw e;
        }
    }

    /**
     * Requests that arrive while a store's list is being read wait for that one read. Without this, everyone turned to
     * the database at the same moment whenever Redis paused, and it ran out of connections.
     */
    private String readOnce(String storeId, String change) {
        var mine = new CompletableFuture<String>();
        var other = reading.putIfAbsent(storeId, mine);
        if (other != null) {
            try {
                return other.join();
            } catch (CompletionException e) {
                throw e.getCause() instanceof RuntimeException cause ? cause : e;
            }
        }
        try {
            var products = read(storeId);
            var list = json.writeValueAsString(products);
            // Only the reader saves it. Those who waited may know a newer change number than this list has.
            cache.save(storeId, change, list);
            if (!products.products().isEmpty()) {
                lastRead.put(storeId, list);
            }
            mine.complete(list);
            return list;
        } catch (Throwable e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            reading.remove(storeId, mine);
        }
    }

    private static ResponseEntity<String> answer(String source, String list) {
        Metrics.counter("flashsale.product.lists", "source", source).increment();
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
