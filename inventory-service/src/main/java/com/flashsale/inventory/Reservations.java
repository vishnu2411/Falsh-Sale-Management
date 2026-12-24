package com.flashsale.inventory;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.flashsale.common.ApiException;
import com.flashsale.common.Outbox;
import com.flashsale.common.Topics;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The life of a reservation. Each public method is one transaction that changes the reservation, the stock counts and
 * the outbox together. Each locks the stock row first and reservations second, so two of them cannot deadlock.
 */
@Component
class Reservations {

    record Request(String userId, int qty) {
    }

    record Held(UUID id, Instant expiresAt) {
    }

    /** What a confirm or release did. ALREADY_DONE is a repeat of the same call and is as good as DONE. */
    enum Outcome { DONE, ALREADY_DONE, REJECTED }

    private record Row(UUID id, String storeId, String productId, int qty, String status, String orderId) {
        ProductKey product() {
            return new ProductKey(storeId, productId);
        }
    }

    private record Confirmed(String storeId, String productId, UUID reservationId, String orderId, int qty) {
    }

    /** Null fields are left out, because a reservation that expires may never have had an order. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record Released(String storeId, String productId, UUID reservationId, String orderId, int qty,
                            String reason) {
    }

    private final JdbcClient jdbc;
    private final StockTable stock;
    private final Outbox outbox;
    private final ReservationProperties properties;

    Reservations(JdbcClient jdbc, StockTable stock, Outbox outbox, ReservationProperties properties) {
        this.jdbc = jdbc;
        this.stock = stock;
        this.outbox = outbox;
        this.properties = properties;
    }

    /**
     * Reserves for several buyers of one product in one transaction, which locks the stock row once and waits for the
     * disk once.
     *
     * @return one entry per request, in the same order. Empty means not enough stock was left
     */
    @Transactional
    public List<Optional<Held>> reserve(ProductKey product, List<Request> requests) {
        var granted = new boolean[requests.size()];
        var counts = stock.hold(product, requests.stream().mapToInt(Request::qty).sum());
        if (counts.isPresent()) {
            Arrays.fill(granted, true);
        } else {
            // Not enough for everyone, so go one by one in order of arrival. We hold no lock yet if the group
            // failed, but each single hold checks the stock again, so that is safe.
            int tooMany = Integer.MAX_VALUE;
            for (int i = 0; i < granted.length; i++) {
                int qty = requests.get(i).qty();
                if (qty >= tooMany) {
                    continue;
                }
                var single = stock.hold(product, qty);
                if (single.isPresent()) {
                    granted[i] = true;
                    counts = single;
                } else {
                    tooMany = qty;
                }
            }
        }

        var ids = new ArrayList<UUID>();
        var users = new ArrayList<String>();
        var quantities = new ArrayList<Integer>();
        for (int i = 0; i < granted.length; i++) {
            if (granted[i]) {
                ids.add(UUID.randomUUID());
                users.add(requests.get(i).userId());
                quantities.add(requests.get(i).qty());
            }
        }
        if (ids.isEmpty()) {
            // A typing mistake should not look like a sell-out. Asked once per group, not once per buyer.
            if (!stock.exists(product)) {
                throw ApiException.notFound("Product");
            }
            return requests.stream().map(request -> Optional.<Held>empty()).toList();
        }

        // The database's clock sets the expiry and later judges it, so the services' clocks do not matter.
        var expiresAt = jdbc.sql("""
                        INSERT INTO reservation (id, store_id, product_id, user_id, qty, expires_at)
                        SELECT id, :storeId, :productId, user_id, qty, now() + :ttlMillis * interval '1 millisecond'
                        FROM unnest(:ids, :users, :quantities) AS buyer (id, user_id, qty)
                        RETURNING expires_at
                        """)
                .param("storeId", product.storeId())
                .param("productId", product.productId())
                .param("ttlMillis", properties.ttl().toMillis())
                .param("ids", new SqlArrayValue("uuid", ids.toArray()))
                .param("users", new SqlArrayValue("text", users.toArray()))
                .param("quantities", new SqlArrayValue("int4", quantities.toArray()))
                .query((row, n) -> row.getTimestamp("expires_at").toInstant())
                .list().getFirst();
        stock.announce(product, counts.orElseThrow(), "reserved");

        var next = ids.iterator();
        var results = new ArrayList<Optional<Held>>();
        for (var ok : granted) {
            results.add(ok ? Optional.of(new Held(next.next(), expiresAt)) : Optional.empty());
        }
        return results;
    }

    /** Turns held units into sold ones. A reservation past its expiry can still be confirmed until it is swept. */
    @Transactional
    public Outcome confirm(UUID id, String orderId) {
        return end(id, "CONFIRMED", orderId, row -> {
            stock.announce(row.product(), stock.sellHeld(row.product(), row.qty()), "confirmed");
            outbox.add(Topics.RESERVATIONS, row.product().eventKey(), "ReservationConfirmed", 1,
                    new Confirmed(row.storeId(), row.productId(), id, orderId, row.qty()));
        });
    }

    /** Puts held units back on sale because the order did not go through. */
    @Transactional
    public Outcome release(UUID id, String orderId, String reason) {
        return end(id, "RELEASED", orderId, row -> {
            stock.announce(row.product(), stock.putBackHeld(row.product(), row.qty()), "released");
            outbox.add(Topics.RESERVATIONS, row.product().eventKey(), "ReservationReleased", 1,
                    new Released(row.storeId(), row.productId(), id, orderId, row.qty(), reason));
        });
    }

    private Outcome end(UUID id, String status, String orderId, Consumer<Row> move) {
        var found = find(id);
        if (found.isEmpty()) {
            return Outcome.REJECTED;
        }
        stock.lock(found.get().product());
        // Only one caller can move it out of HELD. The rest update no rows and must not touch the stock.
        boolean won = jdbc.sql("""
                        UPDATE reservation SET status = :status, order_id = :orderId, ended_at = now()
                        WHERE id = :id AND status = 'HELD'
                        """)
                .param("status", status).param("orderId", orderId).param("id", id)
                .update() == 1;
        if (won) {
            move.accept(found.get());
            return Outcome.DONE;
        }
        // Read again: it may have ended while we waited for the lock.
        var now = find(id).orElseThrow();
        return now.status().equals(status) && orderId.equals(now.orderId()) ? Outcome.ALREADY_DONE : Outcome.REJECTED;
    }

    private Optional<Row> find(UUID id) {
        return jdbc.sql("SELECT id, store_id, product_id, qty, status, order_id FROM reservation WHERE id = :id")
                .param("id", id).query(Row.class).optional();
    }

    /** Products with something to expire. Takes no locks, so the answer can be out of date. */
    List<ProductKey> productsWithExpired() {
        return jdbc.sql("""
                        SELECT DISTINCT store_id, product_id FROM reservation
                        WHERE status = 'HELD' AND expires_at <= now()
                        """)
                .query(ProductKey.class).list();
    }

    /** @return how many expired. Call again while it returns the limit */
    @Transactional
    public int expire(ProductKey product, int limit) {
        stock.lock(product);
        var expired = jdbc.sql("""
                        UPDATE reservation SET status = 'EXPIRED', ended_at = now()
                        WHERE status = 'HELD' AND id IN (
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
        if (!expired.isEmpty()) {
            var counts = stock.putBackHeld(product, expired.stream().mapToInt(Row::qty).sum());
            stock.announce(product, counts, "expired");
            for (var row : expired) {
                outbox.add(Topics.RESERVATIONS, product.eventKey(), "ReservationReleased", 1,
                        new Released(row.storeId(), row.productId(), row.id(), null, row.qty(), "expired"));
            }
        }
        return expired.size();
    }
}
