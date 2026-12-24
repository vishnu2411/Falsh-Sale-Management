package com.flashsale.catalog;

import java.util.Map;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.stereotype.Component;

/**
 * Rebuilds the product list by reading every stock event again, while shoppers keep using it. The edge does not
 * expose this. scripts/rebuild-catalog.sh calls it.
 */
@Component
@Endpoint(id = "rebuild")
class RebuildEndpoint {

    private final ProductView view;
    private final StockListener listener;

    RebuildEndpoint(ProductView view, StockListener listener) {
        this.view = view;
        this.listener = listener;
    }

    @WriteOperation
    Map<String, Integer> rebuild() {
        // In this order, or events read again before the reset would be ignored as old.
        int rows = view.distrustEverything();
        listener.seekToBeginning();
        return Map.of("rows_to_check", rows);
    }
}
