package com.flashsale.inventory;

import com.flashsale.common.CorrelationId;
import com.flashsale.common.EventReader;
import com.flashsale.common.EventTypes;
import com.flashsale.common.ProductKey;
import com.flashsale.common.Topics;
import com.flashsale.inventory.Reservations.Outcome;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Does what checkout asks. A repeated command finds the reservation already ended and changes nothing, so there is no
 * need to remember which commands were seen.
 */
@Component
class CommandListener {

    private static final Logger log = LoggerFactory.getLogger(CommandListener.class);

    private record Command(String storeId, String productId, UUID reservationId, String orderId, int qty,
                           String reason) {
        Command {
            if (storeId == null || productId == null || reservationId == null || orderId == null) {
                throw new IllegalArgumentException("store_id, product_id, reservation_id and order_id are required");
            }
        }
    }

    private final EventReader events;
    private final Reservations reservations;
    private final InventoryEvents inventoryEvents;

    CommandListener(EventReader events, Reservations reservations, InventoryEvents inventoryEvents) {
        this.events = events;
        this.reservations = reservations;
        this.inventoryEvents = inventoryEvents;
    }

    /** One transaction, so the stock change and the answer to checkout are saved together. */
    @Transactional
    @KafkaListener(topics = {Topics.COMMANDS, Topics.OWN_REPLAYS})
    public void receive(ConsumerRecord<String, String> message) {
        var event = events.read(message);
        try (var ignored = CorrelationId.use(event.correlationId())) {
            switch (event.type()) {
                case EventTypes.CONFIRM_RESERVATION -> confirm(events.data(event, 1, Command.class));
                case EventTypes.RELEASE_RESERVATION -> {
                    var command = events.data(event, 1, Command.class);
                    // Nothing to answer if it was refused: the units are back on sale either way.
                    reservations.release(command.reservationId(), command.orderId(), command.reason());
                }
                default -> log.debug("Ignored {}", event.type());
            }
        }
    }

    private void confirm(Command command) {
        if (reservations.confirm(command.reservationId(), command.orderId()) != Outcome.REJECTED) {
            return;
        }
        var reason = switch (reservations.status(command.reservationId()).orElse(null)) {
            case null -> "not_found";
            case EXPIRED -> "expired";
            default -> "released";
        };
        log.warn("Could not confirm reservation {} of a paid order: {}", command.reservationId(), reason);
        inventoryEvents.confirmRejected(new ProductKey(command.storeId(), command.productId()), command.reservationId(),
                command.orderId(), command.qty(), reason);
    }
}
