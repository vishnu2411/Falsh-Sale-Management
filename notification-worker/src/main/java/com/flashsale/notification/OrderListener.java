package com.flashsale.notification;

import com.flashsale.common.CorrelationId;
import com.flashsale.common.EventReader;
import com.flashsale.common.EventTypes;
import com.flashsale.common.Topics;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Tells customers how their order ended. Sending is only a log line here. The table row decides whether it was
 * already sent, so repeated events and replays tell nobody twice.
 */
@Component
class OrderListener {

    private static final Logger log = LoggerFactory.getLogger(OrderListener.class);

    private record OrderEnded(String orderId, String userId, int qty, Boolean refunded) {
        OrderEnded {
            if (orderId == null || userId == null) {
                throw new IllegalArgumentException("order_id and user_id are required");
            }
        }
    }

    private final EventReader events;
    private final JdbcClient jdbc;

    OrderListener(EventReader events, JdbcClient jdbc) {
        this.events = events;
        this.jdbc = jdbc;
    }

    @KafkaListener(topics = {Topics.ORDERS, Topics.OWN_REPLAYS})
    void receive(ConsumerRecord<String, String> message) {
        var event = events.read(message);
        try (var ignored = CorrelationId.use(event.correlationId())) {
            switch (event.type()) {
                case EventTypes.ORDER_CONFIRMED -> {
                    var order = events.data(event, 1, OrderEnded.class);
                    tell(event.eventId(), "confirmed", order, "Your order is confirmed. Items: " + order.qty() + ".");
                }
                case EventTypes.ORDER_CANCELLED -> {
                    var order = events.data(event, 1, OrderEnded.class);
                    // A payment can arrive after an order was cancelled. The refund is then news of its own.
                    boolean refunded = Boolean.TRUE.equals(order.refunded());
                    tell(event.eventId(), refunded ? "refunded" : "cancelled", order, "Your order was cancelled."
                            + (refunded ? " Your payment was refunded." : ""));
                }
                default -> log.debug("Nothing to say about {}", event.type());
            }
        }
    }

    private void tell(UUID eventId, String kind, OrderEnded order, String text) {
        boolean first = jdbc.sql("""
                        INSERT INTO notification (order_id, kind, event_id, user_id, message)
                        VALUES (:orderId, :kind, :eventId, :userId, :message)
                        ON CONFLICT DO NOTHING
                        """)
                .param("orderId", order.orderId()).param("kind", kind).param("eventId", eventId)
                .param("userId", order.userId()).param("message", text)
                .update() == 1;
        if (first) {
            log.info("Told user {} about order {}: {}", order.userId(), order.orderId(), text);
        }
    }
}
