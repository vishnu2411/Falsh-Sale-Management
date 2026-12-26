package com.flashsale.checkout;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.flashsale.common.EventTypes;
import com.flashsale.common.Outbox;
import com.flashsale.common.Topics;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Every command and event that checkout sends. They go into the outbox, so each method must be called inside the
 * transaction that changes the order.
 */
@Component
class OrderEvents {

    private static final int SCHEMA_VERSION = 1;

    /** Null fields are left out, because each message has only some of them. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record OrderData(String storeId, String productId, UUID reservationId, UUID orderId, int qty,
                             String userId, String reason, Boolean refunded) {
    }

    private final Outbox outbox;

    OrderEvents(Outbox outbox) {
        this.outbox = outbox;
    }

    /** Asks inventory to turn the held units into sold ones. */
    void confirmReservation(Order order) {
        command(order, EventTypes.CONFIRM_RESERVATION, null);
    }

    /** Asks inventory to put the held units back on sale. */
    void releaseReservation(Order order, String reason) {
        command(order, EventTypes.RELEASE_RESERVATION, reason);
    }

    void confirmed(Order order) {
        news(order, EventTypes.ORDER_CONFIRMED, null, null);
    }

    void cancelled(Order order, String reason, boolean refunded) {
        news(order, EventTypes.ORDER_CANCELLED, reason, refunded);
    }

    /** Same key as inventory's own events, so commands for one product are handled in order. */
    private void command(Order order, String type, String reason) {
        outbox.add(Topics.COMMANDS, order.product().eventKey(), type, SCHEMA_VERSION, new OrderData(order.storeId(),
                order.productId(), order.reservationId(), order.id(), order.qty(), null, reason, null));
    }

    private void news(Order order, String type, String reason, Boolean refunded) {
        outbox.add(Topics.ORDERS, order.id().toString(), type, SCHEMA_VERSION, new OrderData(order.storeId(),
                order.productId(), order.reservationId(), order.id(), order.qty(), order.userId(), reason, refunded));
    }
}
