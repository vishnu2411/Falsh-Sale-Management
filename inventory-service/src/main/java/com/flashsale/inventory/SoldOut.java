package com.flashsale.inventory;

import com.flashsale.common.AfterCommit;
import com.flashsale.common.ProductKey;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * Remembers which products have nothing left, so that most of a crowd gets its answer without touching the database.
 * It can only refuse. Every sale is still decided by PostgreSQL.
 *
 * <p>When units come back, this copy of the service forgets at once. Other copies cannot be told, so an entry also
 * ends by itself after a second.
 */
@Component
class SoldOut {

    private static final long LIFETIME = TimeUnit.SECONDS.toNanos(1);

    private final ConcurrentHashMap<ProductKey, Long> since = new ConcurrentHashMap<>();
    private final AtomicLong restocks = new AtomicLong();

    boolean test(ProductKey product) {
        var at = since.get(product);
        return at != null && System.nanoTime() - at < LIFETIME;
    }

    /** Read this before looking at the stock, and pass it to markAfterCommit(). */
    long restocks() {
        return restocks.get();
    }

    /**
     * Without the count, this could happen: we see zero, another transaction returns units and clears the entry, and
     * then we set it again from old knowledge.
     */
    void markAfterCommit(ProductKey product, long restocksBefore) {
        AfterCommit.run(() -> since.compute(product, (key, at) ->
                restocks.get() == restocksBefore ? Long.valueOf(System.nanoTime()) : at));
    }

    void clearAfterCommit(ProductKey product) {
        AfterCommit.run(() -> since.compute(product, (key, at) -> {
            restocks.incrementAndGet();
            return null;
        }));
    }
}
