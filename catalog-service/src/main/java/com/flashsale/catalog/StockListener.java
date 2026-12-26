package com.flashsale.catalog;

import com.flashsale.catalog.ProductView.Update;
import com.flashsale.common.BadEventException;
import com.flashsale.common.EventErrors;
import com.flashsale.common.EventReader;
import com.flashsale.common.EventTypes;
import com.flashsale.common.ProductKey;
import com.flashsale.common.Topics;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;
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
    private final ProductCache cache;

    StockListener(EventReader events, ProductView view, ProductCache cache) {
        this.events = events;
        this.view = view;
        this.cache = cache;
    }

    @KafkaListener(topics = {Topics.STOCK, Topics.OWN_REPLAYS})
    void receive(List<ConsumerRecord<String, String>> messages) {
        // Each update with the position of its message, so that a failure can name the right one.
        var updates = new TreeMap<Integer, Update>();
        for (int position = 0; position < messages.size(); position++) {
            try {
                var update = read(messages.get(position));
                if (update.isPresent()) {
                    updates.put(position, update.get());
                }
            } catch (BadEventException e) {
                // Save the good ones before it. Spring then moves the bad one aside and calls again with the rest.
                save(updates.values());
                throw new BatchListenerFailedException("Bad event", e, position);
            }
        }
        try {
            save(updates.values());
        } catch (RuntimeException e) {
            if (EventErrors.isOutage(e)) {
                throw e;
            }
            saveOneByOne(updates);
        }
    }

    /** Empty for a type of event that the catalog does not need. */
    private Optional<Update> read(ConsumerRecord<String, String> message) {
        var event = events.read(message);
        if (!event.type().equals(EventTypes.STOCK_CHANGED)) {
            return Optional.empty();
        }
        var data = events.data(event, 1, StockChanged.class);
        return Optional.of(new Update(new ProductKey(data.storeId(), data.productId()), data.available(),
                data.version(), event.occurredAt()));
    }

    /** One event broke the whole group. This finds it, so that only that one is set aside. */
    private void saveOneByOne(SortedMap<Integer, Update> updates) {
        updates.forEach((position, update) -> {
            try {
                save(List.of(update));
            } catch (RuntimeException culprit) {
                throw new BatchListenerFailedException("Could not save an event", culprit, position);
            }
        });
    }

    private void save(Collection<Update> updates) {
        view.apply(updates);
        cache.changed(updates.stream().map(update -> update.product().storeId()).collect(Collectors.toSet()));
        // How old the shown stock was. After a rebuild this also counts very old events.
        updates.forEach(update -> Metrics.timer("flashsale.catalog.delay")
                .record(Duration.between(update.at(), Instant.now())));
    }
}
