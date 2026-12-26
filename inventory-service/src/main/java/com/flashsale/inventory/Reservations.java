package com.flashsale.inventory;

import static com.flashsale.inventory.ReservationStatus.CONFIRMED;
import static com.flashsale.inventory.ReservationStatus.EXPIRED;
import static com.flashsale.inventory.ReservationStatus.RELEASED;

import com.flashsale.common.AfterCommit;
import com.flashsale.common.ApiException;
import com.flashsale.common.ProductKey;
import com.flashsale.inventory.ReservationTable.NewReservation;
import com.flashsale.inventory.ReservationTable.Row;
import com.flashsale.inventory.StockTable.Counts;
import io.micrometer.core.instrument.Metrics;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The life of a reservation. Each public method is one transaction that changes the reservation, the stock counts and
 * the outbox together. Each locks the stock row first and reservations second, so two of them cannot deadlock.
 *
 * <p>The SQL is in {@link StockTable} and {@link ReservationTable}.
 */
@Component
class Reservations {

    record Request(String userId, int qty) {
    }

    record Held(UUID id, Instant expiresAt) {
    }

    record Details(UUID reservationId, String storeId, String productId, int qty, boolean open) {
    }

    /** What a confirm or release did. ALREADY_DONE is a repeat of the same call and is as good as DONE. */
    enum Outcome { DONE, ALREADY_DONE, REJECTED }

    /**
     * Who gets units, before anything is written about them.
     *
     * @param answers one entry per request, in the same order. Empty means not enough stock was left
     * @param counts  the stock after the last hold, or null if there was none
     * @param soldOut true if not even one unit could be had
     */
    private record Grant(List<Optional<NewReservation>> answers, Counts counts, boolean soldOut) {

        List<NewReservation> reservations() {
            return answers.stream().flatMap(Optional::stream).toList();
        }
    }

    private static final Logger log = LoggerFactory.getLogger(Reservations.class);

    private final StockTable stock;
    private final ReservationTable table;
    private final InventoryEvents events;
    private final SoldOut soldOut;
    private final ReservationProperties properties;

    Reservations(StockTable stock, ReservationTable table, InventoryEvents events, SoldOut soldOut,
                 ReservationProperties properties) {
        this.stock = stock;
        this.table = table;
        this.events = events;
        this.soldOut = soldOut;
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
        long restocksBefore = soldOut.restocks();
        var grant = holdStock(product, requests);
        var reservations = grant.reservations();
        if (reservations.isEmpty()) {
            // A typing mistake should not look like a sell-out. Asked once per group, not once per buyer.
            if (!stock.exists(product)) {
                throw ApiException.notFound("Product");
            }
            if (grant.soldOut()) {
                soldOut.markAfterCommit(product, restocksBefore);
            }
            return requests.stream().map(request -> Optional.<Held>empty()).toList();
        }
        var expiresAt = table.insert(product, reservations, properties.ttl());
        events.stockChanged(product, grant.counts(), "reserved");
        countUnitsAfterCommit("reserved", reservations.stream().mapToInt(NewReservation::qty).sum());
        if (grant.counts().available() == 0) {
            soldOut.markAfterCommit(product, restocksBefore);
        }
        return grant.answers().stream()
                .map(answer -> answer.map(reservation -> new Held(reservation.id(), expiresAt)))
                .toList();
    }

    private Grant holdStock(ProductKey product, List<Request> requests) {
        return stock.hold(product, requests.stream().mapToInt(Request::qty).sum())
                .map(counts -> new Grant(requests.stream().map(Reservations::granted).toList(), counts, false))
                .orElseGet(() -> holdOneByOne(product, requests));
    }

    /**
     * Not enough for everyone, so go one by one in order of arrival. We hold no lock yet when the group failed, but
     * each single hold checks the stock again, so that is safe.
     */
    private Grant holdOneByOne(ProductKey product, List<Request> requests) {
        var answers = new ArrayList<Optional<NewReservation>>();
        Counts latest = null;
        int tooMany = Integer.MAX_VALUE;
        for (var request : requests) {
            // Whoever wants at least as much as someone already refused is not worth another query.
            var counts = request.qty() < tooMany ? stock.hold(product, request.qty()) : Optional.<Counts>empty();
            if (counts.isPresent()) {
                latest = counts.get();
                answers.add(granted(request));
            } else {
                tooMany = Math.min(tooMany, request.qty());
                answers.add(Optional.empty());
            }
        }
        return new Grant(answers, latest, tooMany == 1);
    }

    private static Optional<NewReservation> granted(Request request) {
        return Optional.of(new NewReservation(UUID.randomUUID(), request.userId(), request.qty()));
    }

    /**
     * Keeps the stock held for longer because its owner has started to pay. This happens once per reservation, so
     * nobody can hold stock forever by checking out again and again.
     *
     * <p>It locks only the reservation, never the stock row, so it cannot deadlock with the other methods.
     *
     * @return empty if the reservation has ended
     */
    @Transactional
    public Optional<Details> startCheckout(UUID id, String userId) {
        table.extendOnce(id, userId, properties.paymentHold());
        var found = table.findDetails(id, userId).orElseThrow(() -> ApiException.notFound("Reservation"));
        return found.open() ? Optional.of(found) : Optional.empty();
    }

    /**
     * Turns held units into sold ones. The customer has paid, so if the reservation expired first, this takes the
     * units from what is left. Only when there are not enough is it rejected.
     */
    @Transactional
    public Outcome confirm(UUID id, String orderId) {
        var outcome = end(id, CONFIRMED, orderId,
                row -> recordSale(row, orderId, stock.sellHeld(row.product(), row.qty())));
        return outcome == Outcome.REJECTED && retake(id, orderId) ? Outcome.DONE : outcome;
    }

    /** Runs after end(), which has locked the stock row, so nothing here can change underneath us. */
    private boolean retake(UUID id, String orderId) {
        var row = table.find(id).filter(it -> it.status() == EXPIRED).orElse(null);
        if (row == null) {
            return false;
        }
        var counts = stock.sellAvailable(row.product(), row.qty());
        if (counts.isEmpty()) {
            return false;
        }
        table.confirmExpired(id, orderId);
        recordSale(row, orderId, counts.get());
        return true;
    }

    private void recordSale(Row row, String orderId, Counts counts) {
        events.stockChanged(row.product(), counts, "confirmed");
        events.confirmed(row.product(), row.id(), orderId, row.qty());
        countUnitsAfterCommit("sold", row.qty());
        AfterCommit.run(() -> log.info("Sold reservation {} to order {}", row.id(), orderId));
    }

    /** Empty if there is no such reservation. */
    Optional<ReservationStatus> status(UUID id) {
        return table.find(id).map(Row::status);
    }

    /** Puts held units back on sale because the order did not go through. */
    @Transactional
    public Outcome release(UUID id, String orderId, String reason) {
        return end(id, RELEASED, orderId, row -> {
            events.stockChanged(row.product(), stock.putBackHeld(row.product(), row.qty()), "released");
            events.released(row.product(), id, orderId, row.qty(), reason);
            countUnitsAfterCommit("released", row.qty());
            AfterCommit.run(() -> log.info("Released reservation {} of order {}: {}", id, orderId, reason));
        });
    }

    /** @param move changes the stock. It runs only for the one caller that ended the reservation */
    private Outcome end(UUID id, ReservationStatus status, String orderId, Consumer<Row> move) {
        var found = table.find(id);
        if (found.isEmpty()) {
            return Outcome.REJECTED;
        }
        stock.lock(found.get().product());
        if (table.end(id, status, orderId)) {
            move.accept(found.get());
            return Outcome.DONE;
        }
        // Read again: it may have ended while we waited for the lock.
        var now = table.find(id).orElseThrow();
        return now.status() == status && orderId.equals(now.orderId()) ? Outcome.ALREADY_DONE : Outcome.REJECTED;
    }

    List<ProductKey> productsWithExpired() {
        return table.productsWithExpired();
    }

    /** @return how many expired. Call again while it returns the limit */
    @Transactional
    public int expire(ProductKey product, int limit) {
        stock.lock(product);
        var expired = table.expire(product, limit);
        if (!expired.isEmpty()) {
            int units = expired.stream().mapToInt(Row::qty).sum();
            events.stockChanged(product, stock.putBackHeld(product, units), "expired");
            expired.forEach(row -> events.released(product, row.id(), null, row.qty(), "expired"));
            countUnitsAfterCommit("expired", units);
        }
        return expired.size();
    }

    private static void countUnitsAfterCommit(String change, int units) {
        AfterCommit.run(() -> Metrics.counter("flashsale.stock.units", "change", change).increment(units));
    }
}
