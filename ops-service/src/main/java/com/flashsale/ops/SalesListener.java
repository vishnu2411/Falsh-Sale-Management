package com.flashsale.ops;

import com.flashsale.common.BadEventException;
import com.flashsale.common.EventReader;
import com.flashsale.common.EventTypes;
import com.flashsale.common.ProductKey;
import com.flashsale.common.Topics;
import com.flashsale.ops.Sales.Change;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Reads all stock events from the beginning at every start, under a new group name each time. Nothing is committed,
 * so Kafka forgets the group when this stops.
 */
@Component
class SalesListener {

    private static final Logger log = LoggerFactory.getLogger(SalesListener.class);

    private record StockChanged(String storeId, String productId, Integer available, Integer sold, long version,
                                String reason) {
        StockChanged {
            if (storeId == null || productId == null || available == null || sold == null || version < 1) {
                throw new IllegalArgumentException("store_id, product_id, available, sold and version are required");
            }
        }
    }

    private final EventReader events;
    private final Sales sales;

    SalesListener(EventReader events, Sales sales) {
        this.events = events;
        this.sales = sales;
    }

    @KafkaListener(topics = Topics.STOCK, groupId = "ops-#{T(java.util.UUID).randomUUID()}")
    void receive(List<ConsumerRecord<String, String>> messages) {
        for (var message : messages) {
            try {
                var event = events.read(message);
                if (event.type().equals(EventTypes.STOCK_CHANGED)) {
                    var stock = events.data(event, 1, StockChanged.class);
                    sales.changed(new Change(new ProductKey(stock.storeId(), stock.productId()), stock.available(),
                            stock.sold(), stock.version(), "seeded".equals(stock.reason()), event.occurredAt()));
                }
            } catch (BadEventException e) {
                // The catalog reads the same topic and has already set it aside in its dead-letter topic.
                log.debug("Skipped an event at {}@{}", message.partition(), message.offset(), e);
            }
        }
    }
}
