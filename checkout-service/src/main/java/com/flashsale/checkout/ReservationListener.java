package com.flashsale.checkout;

import com.flashsale.common.CorrelationId;
import com.flashsale.common.EventReader;
import com.flashsale.common.EventTypes;
import com.flashsale.common.Topics;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Inventory's answers. Repeats are harmless, because Orders ignores news that does not fit the order's status. */
@Component
class ReservationListener {

    private record Answer(UUID orderId) {
        Answer {
            if (orderId == null) {
                throw new IllegalArgumentException("order_id is required");
            }
        }
    }

    private final EventReader events;
    private final Orders orders;

    ReservationListener(EventReader events, Orders orders) {
        this.events = events;
        this.orders = orders;
    }

    @KafkaListener(topics = {Topics.RESERVATIONS, Topics.OWN_REPLAYS})
    void receive(ConsumerRecord<String, String> message) {
        var event = events.read(message);
        try (var ignored = CorrelationId.use(event.correlationId())) {
            switch (event.type()) {
                case EventTypes.RESERVATION_CONFIRMED ->
                        orders.stockSold(events.data(event, 1, Answer.class).orderId());
                case EventTypes.RESERVATION_CONFIRM_REJECTED ->
                        orders.stockGone(events.data(event, 1, Answer.class).orderId());
                // ReservationReleased needs no reaction: the order that asked for it is already cancelled.
                default -> { }
            }
        }
    }
}
