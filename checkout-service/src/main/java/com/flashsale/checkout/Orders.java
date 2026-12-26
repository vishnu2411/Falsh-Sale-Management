package com.flashsale.checkout;

import com.flashsale.checkout.InventoryClient.Held;
import com.flashsale.common.AfterCommit;
import com.flashsale.common.CorrelationId;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The life of an order, and the one place that decides what each piece of news means.
 *
 * <pre>
 * PENDING_PAYMENT --paid--> PAID --stock sold--> CONFIRMED
 *        |                    |
 *        | declined           | stock gone
 *        | or timed out       v
 *        +--> CANCELLED --> REFUNDING --> REFUNDED
 *                 paid late
 * </pre>
 *
 * Every step locks the order, looks at its status, and saves the new status and its events together. News that does
 * not fit the status is old or repeated and changes nothing. That is what makes repeats safe.
 *
 * <p>The SQL is in {@link OrderTable}, and what other services are told is in {@link OrderEvents}.
 */
@Component
class Orders {

    private static final Logger log = LoggerFactory.getLogger(Orders.class);

    private final OrderTable table;
    private final OrderEvents events;

    Orders(OrderTable table, OrderEvents events) {
        this.table = table;
        this.events = events;
    }

    Optional<Order> find(UUID id, String userId) {
        return table.find(id, userId);
    }

    /** Creates the order, or returns the one that already exists for this reservation. */
    @Transactional
    public Order create(String userId, String key, Held held) {
        var id = UUID.randomUUID();
        if (table.insert(id, userId, held, CorrelationId.current())) {
            AfterCommit.run(() -> {
                countOrder(OrderStatus.PENDING_PAYMENT);
                log.info("Order {} created for reservation {} of user {}", id, held.reservationId(), userId);
            });
        }
        return remember(userId, key, table.findByReservation(held.reservationId(), userId).orElseThrow());
    }

    /** Ties the key to the order, unless the key already belongs to another one. */
    @Transactional
    public Order remember(String userId, String key, Order order) {
        table.insertKey(userId, key, order.id());
        return table.findByKey(userId, key).orElseThrow().requireReservation(order.reservationId());
    }

    /** @return false if there is no such order */
    @Transactional
    public boolean paid(UUID id) {
        return change(id, order -> {
            switch (order.status()) {
                case PENDING_PAYMENT -> {
                    move(order, OrderStatus.PAID, null);
                    events.confirmReservation(order);
                }
                // The stock is already back on sale, so the customer gets the money back instead.
                case CANCELLED -> move(order, OrderStatus.REFUNDING, order.cancelReason());
                default -> { }
            }
        });
    }

    /** @return false if there is no such order */
    @Transactional
    public boolean paymentFailed(UUID id) {
        return change(id, order -> cancelUnpaid(order, "payment_failed"));
    }

    @Transactional
    public void timedOut(UUID id) {
        change(id, order -> cancelUnpaid(order, "payment_timed_out"));
    }

    @Transactional
    public void stockSold(UUID id) {
        change(id, order -> {
            if (order.status() == OrderStatus.PAID) {
                move(order, OrderStatus.CONFIRMED, null);
                events.confirmed(order);
            }
        });
    }

    @Transactional
    public void stockGone(UUID id) {
        change(id, order -> {
            if (order.status() == OrderStatus.PAID) {
                move(order, OrderStatus.REFUNDING, "out_of_stock_after_payment");
            }
        });
    }

    @Transactional
    public void refunded(UUID id) {
        change(id, order -> {
            if (order.status() == OrderStatus.REFUNDING) {
                move(order, OrderStatus.REFUNDED, order.cancelReason());
                events.cancelled(order, order.cancelReason(), true);
            }
        });
    }

    private void cancelUnpaid(Order order, String reason) {
        if (order.status() == OrderStatus.PENDING_PAYMENT) {
            move(order, OrderStatus.CANCELLED, reason);
            events.releaseReservation(order, reason);
            events.cancelled(order, reason, false);
        }
    }

    /** Holds the order's row until the transaction ends, so its events are also saved one after another. */
    private boolean change(UUID id, Consumer<Order> step) {
        var order = table.lock(id);
        order.ifPresent(it -> {
            try (var ignored = CorrelationId.use(it.correlationId())) {
                step.accept(it);
            }
        });
        return order.isPresent();
    }

    private void move(Order order, OrderStatus status, String reason) {
        double seconds = table.updateStatus(order.id(), status, reason);
        AfterCommit.run(() -> {
            countOrder(status);
            if (status == OrderStatus.CONFIRMED) {
                Metrics.timer("flashsale.order.confirmed").record(Duration.ofMillis((long) (seconds * 1000)));
            }
            log.info("Order {} went from {} to {} after {} s{}", order.id(), order.status(), status, seconds,
                    reason == null ? "" : ": " + reason);
        });
    }

    private static void countOrder(OrderStatus status) {
        Metrics.counter("flashsale.orders", "status", status.name()).increment();
    }
}
