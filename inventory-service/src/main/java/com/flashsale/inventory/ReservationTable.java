package com.flashsale.inventory;

import com.flashsale.common.ProductKey;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;

/**
 * Every statement that touches the reservation table. The database's clock sets each expiry and later judges it, so
 * the services' clocks do not matter.
 */
@Component
class ReservationTable {

    record NewReservation(UUID id, String userId, int qty) {
    }

    record Row(UUID id, String storeId, String productId, int qty, ReservationStatus status, String orderId) {

        ProductKey product() {
            return new ProductKey(storeId, productId);
        }
    }

    private final JdbcClient jdbc;

    ReservationTable(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return when they expire. It is the same moment for all of them */
    Instant insert(ProductKey product, List<NewReservation> reservations, Duration ttl) {
        return jdbc.sql("""
                        INSERT INTO reservation (id, store_id, product_id, user_id, qty, expires_at)
                        SELECT id, :storeId, :productId, user_id, qty, now() + :ttlMillis * interval '1 millisecond'
                        FROM unnest(:ids, :users, :quantities) AS buyer (id, user_id, qty)
                        RETURNING expires_at
                        """)
                .param("storeId", product.storeId())
                .param("productId", product.productId())
                .param("ttlMillis", ttl.toMillis())
                .param("ids", column("uuid", reservations, NewReservation::id))
                .param("users", column("text", reservations, NewReservation::userId))
                .param("quantities", column("int4", reservations, NewReservation::qty))
                .query((row, n) -> row.getTimestamp("expires_at").toInstant())
                .list().getFirst();
    }

    private static SqlArrayValue column(String type, List<NewReservation> reservations,
                                        Function<NewReservation, Object> value) {
        return new SqlArrayValue(type, reservations.stream().map(value).toArray());
    }

    Optional<Row> find(UUID id) {
        return jdbc.sql("SELECT id, store_id, product_id, qty, status, order_id FROM reservation WHERE id = :id")
                .param("id", id).query(Row.class).optional();
    }

    /** Extends an open reservation the first time its owner starts to pay. Any other time it changes nothing. */
    void extendOnce(UUID id, String userId, Duration hold) {
        jdbc.sql("""
                        UPDATE reservation
                        SET expires_at = greatest(expires_at, now() + :holdMillis * interval '1 millisecond'),
                            checkout_at = now()
                        WHERE id = :id AND user_id = :userId AND status = 'HELD' AND expires_at > now()
                          AND checkout_at IS NULL
                        """)
                .param("holdMillis", hold.toMillis()).param("id", id).param("userId", userId)
                .update();
    }

    Optional<Reservations.Details> findDetails(UUID id, String userId) {
        return jdbc.sql("""
                        SELECT id AS reservation_id, store_id, product_id, qty,
                               status = 'HELD' AND expires_at > now() AS open
                        FROM reservation WHERE id = :id AND user_id = :userId
                        """)
                .param("id", id).param("userId", userId).query(Reservations.Details.class).optional();
    }

    /** @return true for the one caller that moved it out of HELD. Nobody else may touch the stock for it */
    boolean end(UUID id, ReservationStatus status, String orderId) {
        return jdbc.sql("""
                        UPDATE reservation SET status = :status, order_id = :orderId, ended_at = now()
                        WHERE id = :id AND status = 'HELD'
                        """)
                .param("status", status.name()).param("orderId", orderId).param("id", id)
                .update() == 1;
    }

    /** For a customer whose payment arrived late. The caller holds the stock row's lock and has taken the units. */
    void confirmExpired(UUID id, String orderId) {
        jdbc.sql("""
                        UPDATE reservation SET status = 'CONFIRMED', order_id = :orderId, ended_at = now()
                        WHERE id = :id AND status = 'EXPIRED'
                        """)
                .param("orderId", orderId).param("id", id).update();
    }

    /** Ends every open reservation of a product whose stock was replaced. */
    void releaseAll(ProductKey product) {
        jdbc.sql("""
                        UPDATE reservation SET status = 'RELEASED', ended_at = now()
                        WHERE store_id = :storeId AND product_id = :productId AND status = 'HELD'
                        """)
                .param("storeId", product.storeId())
                .param("productId", product.productId())
                .update();
    }

    /** Products with something to expire. Takes no locks, so the answer can be out of date. */
    List<ProductKey> productsWithExpired() {
        return jdbc.sql("""
                        SELECT DISTINCT store_id, product_id FROM reservation
                        WHERE status = 'HELD' AND expires_at <= now()
                        """)
                .query(ProductKey.class).list();
    }

    /** @return the ones that expired, at most as many as the limit */
    List<Row> expire(ProductKey product, int limit) {
        return jdbc.sql("""
                        UPDATE reservation SET status = 'EXPIRED', ended_at = now()
                        -- The time is checked twice. A checkout may extend a reservation after the inner query
                        -- chose it, and PostgreSQL then checks only the outer conditions again.
                        WHERE status = 'HELD' AND expires_at <= now() AND id IN (
                            SELECT id FROM reservation
                            WHERE store_id = :storeId AND product_id = :productId
                              AND status = 'HELD' AND expires_at <= now()
                            ORDER BY expires_at LIMIT :limit)
                        RETURNING id, store_id, product_id, qty, status, order_id
                        """)
                .param("storeId", product.storeId())
                .param("productId", product.productId())
                .param("limit", limit)
                .query(Row.class).list();
    }
}
