package com.flashsale.inventory;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.flashsale.common.EventTypes;
import com.flashsale.common.Outbox;
import com.flashsale.common.ProductKey;
import com.flashsale.common.Topics;
import com.flashsale.inventory.StockTable.Counts;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Every event that inventory sends. They go into the outbox, so each method must be called inside the transaction
 * that makes the change.
 */
@Component
class InventoryEvents {

    private static final int SCHEMA_VERSION = 1;

    private record StockChanged(String storeId, String productId, int initial, int available, int held, int sold,
                                long version, String reason) {
    }

    /** Null fields are left out. A sale needs no reason, and a reservation that expires may never have had an order. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record ReservationEnded(String storeId, String productId, UUID reservationId, String orderId, int qty,
                                    String reason) {
    }

    private final Outbox outbox;

    InventoryEvents(Outbox outbox) {
        this.outbox = outbox;
    }

    void stockChanged(ProductKey product, Counts now, String reason) {
        outbox.add(Topics.STOCK, product.eventKey(), EventTypes.STOCK_CHANGED, SCHEMA_VERSION,
                new StockChanged(product.storeId(), product.productId(), now.initial(), now.available(), now.held(),
                        now.sold(), now.version(), reason));
    }

    void confirmed(ProductKey product, UUID reservationId, String orderId, int qty) {
        reservationEnded(EventTypes.RESERVATION_CONFIRMED, product, reservationId, orderId, qty, null);
    }

    /** Tells checkout that a paid order cannot have its units. */
    void confirmRejected(ProductKey product, UUID reservationId, String orderId, int qty, String reason) {
        reservationEnded(EventTypes.RESERVATION_CONFIRM_REJECTED, product, reservationId, orderId, qty, reason);
    }

    /** @param orderId null if the reservation never had an order */
    void released(ProductKey product, UUID reservationId, String orderId, int qty, String reason) {
        reservationEnded(EventTypes.RESERVATION_RELEASED, product, reservationId, orderId, qty, reason);
    }

    private void reservationEnded(String type, ProductKey product, UUID reservationId, String orderId, int qty,
                                  String reason) {
        outbox.add(Topics.RESERVATIONS, product.eventKey(), type, SCHEMA_VERSION, new ReservationEnded(
                product.storeId(), product.productId(), reservationId, orderId, qty, reason));
    }
}
