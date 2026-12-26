package com.flashsale.checkout;

import com.flashsale.checkout.InventoryClient.Held;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Every statement that touches the orders and their idempotency keys. */
@Component
class OrderTable {

    /** How many orders one run of the background job takes on. The next run takes the rest. */
    private static final int WORK_LIMIT = 500;

    private static final String SELECT = """
            SELECT id, reservation_id, user_id, store_id, product_id, qty, status, cancel_reason, correlation_id
            FROM orders\s""";

    private final JdbcClient jdbc;

    OrderTable(JdbcClient jdbc) {
        this.jdbc = jdbc;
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

    /** Holds the order's row until the transaction ends. */
    Optional<Order> lock(UUID id) {
        return jdbc.sql(SELECT + "WHERE id = ? FOR UPDATE").param(id).query(Order.class).optional();
    }

    /**
     * When identical requests arrive together, the unique reservation_id lets one insert win. The others wait for it.
     *
     * @return false if the reservation already has an order
     */
    boolean insert(UUID id, String userId, Held held, String correlationId) {
        return jdbc.sql("""
                        INSERT INTO orders (id, reservation_id, user_id, store_id, product_id, qty, correlation_id)
                        VALUES (:id, :reservationId, :userId, :storeId, :productId, :qty, :correlationId)
                        ON CONFLICT (reservation_id) DO NOTHING
                        """)
                .param("id", id).param("reservationId", held.reservationId()).param("userId", userId)
                .param("storeId", held.storeId()).param("productId", held.productId()).param("qty", held.qty())
                .param("correlationId", correlationId)
                .update() == 1;
    }

    /** Changes nothing if the key is already known. */
    void insertKey(String userId, String key, UUID orderId) {
        jdbc.sql("""
                        INSERT INTO checkout_key (user_id, idempotency_key, order_id) VALUES (?, ?, ?)
                        ON CONFLICT DO NOTHING
                        """)
                .params(userId, key, orderId).update();
    }

    /** @return the order's age in seconds */
    double updateStatus(UUID id, OrderStatus status, String cancelReason) {
        return jdbc.sql("""
                        UPDATE orders SET status = ?, cancel_reason = ?, updated_at = now() WHERE id = ?
                        RETURNING extract(epoch FROM now() - created_at)::float8
                        """)
                .params(status.name(), cancelReason, id).query(Double.class).single();
    }

    void markPaymentRequested(UUID id) {
        jdbc.sql("UPDATE orders SET payment_requested_at = now() WHERE id = ? AND payment_requested_at IS NULL")
                .param(id).update();
    }

    /** Orders whose payment was never requested, because the service stopped in between or the provider was down. */
    List<Order> withoutPaymentRequest(Duration olderThan) {
        return jdbc.sql(SELECT + """
                        WHERE status = 'PENDING_PAYMENT' AND payment_requested_at IS NULL
                          AND created_at < now() - ? * interval '1 millisecond' ORDER BY created_at LIMIT ?""")
                .params(olderThan.toMillis(), WORK_LIMIT).query(Order.class).list();
    }

    List<UUID> unpaidFor(Duration time) {
        return jdbc.sql("""
                        SELECT id FROM orders WHERE status = 'PENDING_PAYMENT'
                          AND created_at < now() - ? * interval '1 millisecond' ORDER BY created_at LIMIT ?""")
                .params(time.toMillis(), WORK_LIMIT).query(UUID.class).list();
    }

    List<UUID> waitingForRefund() {
        return jdbc.sql("SELECT id FROM orders WHERE status = 'REFUNDING' ORDER BY updated_at LIMIT ?")
                .param(WORK_LIMIT).query(UUID.class).list();
    }
}
