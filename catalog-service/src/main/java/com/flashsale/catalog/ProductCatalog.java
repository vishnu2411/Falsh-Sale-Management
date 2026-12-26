package com.flashsale.catalog;

import com.flashsale.catalog.ProductView.Product;
import com.flashsale.common.EventErrors;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Finds a store's product list: in Redis if it is fresh, otherwise in the database, and as a last resort whatever was
 * read before. Lists are kept as finished JSON, so a cached one is passed on without any work.
 */
@Component
class ProductCatalog {

    /** Where a list came from. STALE means that the database cannot answer and this is an old one. */
    enum Source { HIT, MISS, STALE }

    record Listing(Source source, String json) {
    }

    private record StoreProducts(String storeId, List<Product> products) {
    }

    private final ProductView view;
    private final ProductCache cache;
    private final JsonMapper json;
    private final ConcurrentHashMap<String, CompletableFuture<String>> reading = new ConcurrentHashMap<>();
    // For when neither Redis nor the database answers. Only stores that exist are kept, so it cannot grow forever.
    private final ConcurrentHashMap<String, String> lastRead = new ConcurrentHashMap<>();

    ProductCatalog(ProductView view, ProductCache cache, JsonMapper json) {
        this.view = view;
        this.cache = cache;
        this.json = json;
    }

    Listing list(String storeId) {
        var cached = cache.find(storeId);
        if (cached.fresh()) {
            return new Listing(Source.HIT, cached.list());
        }
        try {
            return new Listing(Source.MISS, readOnce(storeId, cached.change()));
        } catch (RuntimeException e) {
            // An old list is more use to a shopper than an error. Reserving checks the real stock anyway.
            var old = cached.list() != null ? cached.list() : lastRead.get(storeId);
            if (EventErrors.isOutage(e) && old != null) {
                return new Listing(Source.STALE, old);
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
            return waitFor(other);
        }
        try {
            // Only the reader saves it. Those who waited may know a newer change number than this list has.
            var list = readAndSave(storeId, change);
            mine.complete(list);
            return list;
        } catch (Throwable e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            reading.remove(storeId, mine);
        }
    }

    private static String waitFor(CompletableFuture<String> read) {
        try {
            return read.join();
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException cause ? cause : e;
        }
    }

    private String readAndSave(String storeId, String change) {
        var products = view.products(storeId);
        var list = json.writeValueAsString(new StoreProducts(storeId, products));
        cache.save(storeId, change, list);
        if (!products.isEmpty()) {
            lastRead.put(storeId, list);
        }
        return list;
    }
}
