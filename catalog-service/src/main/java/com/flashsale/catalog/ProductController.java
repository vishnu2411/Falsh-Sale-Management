package com.flashsale.catalog;

import com.flashsale.common.ValidId;
import io.micrometer.core.instrument.Metrics;
import java.util.Locale;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reads only the catalog's own copy. It must never call inventory, so that browsing survives when inventory does not.
 */
@RestController
class ProductController {

    private final ProductCatalog catalog;

    ProductController(ProductCatalog catalog) {
        this.catalog = catalog;
    }

    /** X-Cache says where the list came from: hit, miss, or stale when the database cannot answer. */
    @GetMapping("/api/stores/{storeId}/products")
    ResponseEntity<String> products(@PathVariable @ValidId String storeId) {
        var listing = catalog.list(storeId);
        var source = listing.source().name().toLowerCase(Locale.ROOT);
        Metrics.counter("flashsale.product.lists", "source", source).increment();
        return ResponseEntity.ok().header("X-Cache", source).contentType(MediaType.APPLICATION_JSON)
                .body(listing.json());
    }
}
