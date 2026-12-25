package com.flashsale.checkout;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.flashsale.checkout.InventoryClient.Held;
import com.flashsale.common.AfterCommit;
import com.flashsale.common.ApiException;
import com.flashsale.common.CorrelationId;
import com.flashsale.common.Outbox;
import com.flashsale.common.Topics;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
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
 */
@Component
class Orders {

    enum Status { PENDING_PAYMENT, PAID, CONFIRMED, CANCELLED, REFUNDING, REFUNDED }

    record Order(UUID id, UUID reservationId, String userId, String storeId, String productId, int qty, Status status,
                 String cancelReason, String correlationId) {
    }

    /** Null fields are left out, because each event has only some of them. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record EventData(String storeId, String productId, UUID reservationId, UUID orderId, int qty, String userId,
                             String reason, Boolean refunded) {
    }

    private static final Logger log = LoggerFactory.getLogger(Orders.class);
    private static final String SELECT = """
            SELECT id, reservation_id, user_id, store_id, product_id, qty, status, cancel_reason, correlation_id
            FROM orders\s""";

    private final JdbcClient jdbc;
    private final Outbox outbox;

    Orders(JdbcClient jdbc, Outbox outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    Optional<Order> find(UUID id, String userId) {
        return jdbc.sql(SELECT + "WHERE id = ? AND user_id = ?").params(id, userId).query(Order.class).optional();
    }

    Optional<Order> findByReservation(UUID reservationId, String userId) {
        return jdbc.sql(SELECT + "WHERE reservation_id = ? AND user_id = ?").params(reservationId, userId)
                .query(Order.class).optional();
    }

    Optional<Order> findByKey(String userId, String key) {
        return jdbc.sql(SELECT + """
                        WHERE id = (SELECT order_id FROM checkout_key WHERE user_id = ? AND idempotency_key = ?)""")
                .params(userId, key).query(Order.class).optional();
    }

    /**
     * Creates the order, or returns the one that already exists for this reservation. When identical requests arrive
     * together, the unique reservation_id lets one insert win. The others wait for it, then read its order.
     */
    @Transactional
    public Order create(String userId, String key, Held held) {
        var id = UUID.randomUUID();
        boolean created = jdbc.sql("""
                        INSERT INTO orders (id, reservation_id, user_id, store_id, product_id, qty, correlation_id)
                        VALUES (:id, :reservationId, :userId, :storeId, :productId, :qty, :correlationId)
                        ON CONFLICT (reservation_id) DO NOTHING
                        """)
                .param("id", id).param("reservationId", held.reservationId()).param("userId", userId)
                .param("storeId", held.storeId()).param("productId", held.productId()).param("qty", held.qty())
                .param("correlationId", CorrelationId.current())
                .update() == 1;
        if (created) {
            AfterCommit.run(() -> {
                Metrics.counter("flashsale.orders", "status", Status.PENDING_PAYMENT.name()).increment();
                log.info("Order {} created for reservation {} of user {}", id, held.reservationId(), userId);
            });
        }
        return remember(userId, key, findByReservation(held.reservationId(), userId).orElseThrow());
    }

    /** Ties the key to the order, unless the key already belongs to another one. */
    @Transactional
    public Order remember(String userId, String key, Order order) {
        jdbc.sql("INSERT INTO checkout_key (user_id, idempotency_key, order_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING")
                .params(userId, key, order.id()).update();
        return requireSame(findByKey(userId, key).orElseThrow(), order.reservationId());
    }

    static Order requireSame(Order order, UUID reservationId) {
        if (!order.reservationId().equals(reservationId)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency_key_reused",
                    "This Idempotency-Key was already used with a different body");
        }
        return order;
    }

    void paymentRequested(UUID id) {
        jdbc.sql("UPDATE orders SET payment_requested_at = now() WHERE id = ? AND payment_requested_at IS NULL")
                .param(id).update();
    }

    /** @return false if there is no such order */
    @Transactional
    public boolean paid(UUID id) {
        return change(id, order -> {
            switch (order.status()) {
                case PENDING_PAYMENT -> {
                    move(order, Status.PAID, null);
                    command(order, "ConfirmReservation", null);
                }
                // The stock is already back on sale, so the customer gets the money back instead.
                case CANCELLED -> move(order, Status.REFUNDING, order.cancelReason());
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
            if (order.status() == Status.PAID) {
                move(order, Status.CONFIRMED, null);
                tellOthers(order, "OrderConfirmed", null, null);
            }
        });
    }

    @Transactional
    public void stockGone(UUID id) {
        change(id, order -> {
            if (order.status() == Status.PAID) {
                move(order, Status.REFUNDING, "out_of_stock_after_payment");
            }
        });
    }

    @Transactional
    public void refunded(UUID id) {
        change(id, order -> {
            if (order.status() == Status.REFUNDING) {
                move(order, Status.REFUNDED, order.cancelReason());
                tellOthers(order, "OrderCancelled", order.cancelReason(), true);
            }
        });
    }

    /** Orders whose payment was never requested, because the service stopped in between or the provider was down. */
    List<Order> withoutPaymentRequest(Duration olderThan) {
        return jdbc.sql(SELECT + """
                        WHERE status = 'PENDING_PAYMENT' AND payment_requested_at IS NULL
                          AND created_at < now() - ? * interval '1 millisecond' ORDER BY created_at LIMIT 500""")
                .param(olderThan.toMillis()).query(Order.class).list();
    }

    List<UUID> unpaidFor(Duration time) {
        return jdbc.sql("""
                        SELECT id FROM orders WHERE status = 'PENDING_PAYMENT'
                          AND created_at < now() - ? * interval '1 millisecond' ORDER BY created_at LIMIT 500""")
                .param(time.toMillis()).query(UUID.class).list();
    }

    List<UUID> waitingForRefund() {
        return jdbc.sql("SELECT id FROM orders WHERE status = 'REFUNDING' ORDER BY updated_at LIMIT 500")
                .query(UUID.class).list();
    }

    private void cancelUnpaid(Order order, String reason) {
        if (order.status() == Status.PENDING_PAYMENT) {
            move(order, Status.CANCELLED, reason);
            command(order, "ReleaseReservation", reason);
            tellOthers(order, "OrderCancelled", reason, false);
        }
    }

    /** Holds the order's row until the transaction ends, so its events are also saved one after another. */
    private boolean change(UUID id, Consumer<Order> step) {
        var order = jdbc.sql(SELECT + "WHERE id = ? FOR UPDATE").param(id).query(Order.class).optional();
        order.ifPresent(it -> {
            try (var ignored = CorrelationId.use(it.correlationId())) {
                step.accept(it);
            }
        });
        return order.isPresent();
    }

    private void move(Order order, Status status, String reason) {
        double seconds = jdbc.sql("""
                        UPDATE orders SET status = ?, cancel_reason = ?, updated_at = now() WHERE id = ?
                        RETURNING extract(epoch FROM now() - created_at)::float8
                        """)
                .params(status.name(), reason, order.id()).query(Double.class).single();
        AfterCommit.run(() -> {
            Metrics.counter("flashsale.orders", "status", status.name()).increment();
            if (status == Status.CONFIRMED) {
                Metrics.timer("flashsale.order.confirmed").record(Duration.ofMillis((long) (seconds * 1000)));
            }
            log.info("Order {} went from {} to {} after {} s{}", order.id(), order.status(), status, seconds,
                    reason == null ? "" : ": " + reason);
        });
    }

    /** Same key as inventory's own events, so commands for one product are handled in order. */
    private void command(Order order, String type, String reason) {
        outbox.add(Topics.COMMANDS, order.storeId() + ":" + order.productId(), type, 1, new EventData(order.storeId(),
                order.productId(), order.reservationId(), order.id(), order.qty(), null, reason, null));
    }

    private void tellOthers(Order order, String type, String reason, Boolean refunded) {
        outbox.add(Topics.ORDERS, order.id().toString(), type, 1, new EventData(order.storeId(), order.productId(),
                order.reservationId(), order.id(), order.qty(), order.userId(), reason, refunded));
    }
}
