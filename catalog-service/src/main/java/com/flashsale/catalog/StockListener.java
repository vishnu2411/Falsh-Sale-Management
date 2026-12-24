package com.flashsale.catalog;

import com.flashsale.catalog.ProductView.Update;
import com.flashsale.common.BadEventException;
import com.flashsale.common.EventErrors;
import com.flashsale.common.EventReader;
import com.flashsale.common.Topics;
import java.util.List;
import java.util.TreeMap;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.AbstractConsumerSeekAware;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.stereotype.Component;

/**
 * Keeps the product list up to date from inventory's events. Kafka's position moves forward only after this returns,
 * so a crash repeats events and never skips them.
 */
@Component
class StockListener extends AbstractConsumerSeekAware {

    private record StockChanged(String storeId, String productId, Integer available, long version) {
        StockChanged {
            if (storeId == null || productId == null || available == null || available < 0 || version < 1) {
                throw new IllegalArgumentException("store_id, product_id, available and version are required");
            }
        }
    }

    private final EventReader events;
    private final ProductView view;

    StockListener(EventReader events, ProductView view) {
        this.events = events;
        this.view = view;
    }

    @KafkaListener(topics = Topics.STOCK)
    void receive(List<ConsumerRecord<String, String>> messages) {
        // Each update with the position of its message, so that a failure can name the right one.
        var updates = new TreeMap<Integer, Update>();
        for (int i = 0; i < messages.size(); i++) {
            try {
                var event = events.read(messages.get(i));
                if (event.type().equals("StockChanged")) {
                    var data = events.data(event, 1, StockChanged.class);
                    updates.put(i, new Update(data.storeId(), data.productId(), data.available(), data.version(),
                            event.occurredAt()));
                }
            } catch (BadEventException e) {
                // Save the good ones before it. Spring then moves the bad one aside and calls again with the rest.
                view.apply(updates.values());
                throw new BatchListenerFailedException("Bad event", e, i);
            }
        }
        try {
            view.apply(updates.values());
        } catch (RuntimeException e) {
            if (EventErrors.isOutage(e)) {
                throw e;
            }
            // One event broke the whole group. Go one by one to find it, so that only that one is set aside.
            updates.forEach((position, update) -> {
                try {
                    view.apply(List.of(update));
                } catch (RuntimeException culprit) {
                    throw new BatchListenerFailedException("Could not save an event", culprit, position);
                }
            });
        }
    }
}
