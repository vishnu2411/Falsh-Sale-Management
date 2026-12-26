package com.flashsale.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flashsale.common.ProductKey;
import com.flashsale.common.UserTokens;
import com.flashsale.inventory.Reservations.Outcome;
import com.flashsale.inventory.Reservations.Request;
import com.flashsale.inventory.StockTable.Counts;
import com.flashsale.test.ApiClient;
import com.flashsale.test.Contracts;
import com.flashsale.test.PostgresContainer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** The background sweep is slowed to once an hour here, so that each test decides when expiry runs. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long",
        "flashsale.reservations.expiry-interval=1h"})
@Import(PostgresContainer.class)
class ReservationTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    UserTokens tokens;
    @Autowired
    StockSeeder seeder;
    @Autowired
    Reservations reservations;
    @Autowired
    ReservationExpiry expiry;
    @Autowired
    TransactionTemplate transactions;
    ApiClient api;
    final ProductKey product = new ProductKey("s1", "p-" + UUID.randomUUID());

    @LocalServerPort
    void port(int port) {
        api = new ApiClient(port);
    }

    /** Whatever a test did, the counts must add up and match the reservations themselves. */
    @AfterEach
    void stockAddsUp() {
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM stock s
                        WHERE available < 0 OR available + held + sold <> initial
                           OR held <> (SELECT coalesce(sum(qty), 0) FROM reservation r WHERE status = 'HELD'
                                       AND r.store_id = s.store_id AND r.product_id = s.product_id)
                        """).query(Integer.class).single()).isZero();
        for (var event : events("inventory.stock.v1")) {
            assertThat(Contracts.problems("stock-changed", event)).isEmpty();
        }
    }

    Counts counts() {
        return jdbc.sql("""
                        SELECT initial, available, held, sold, version FROM stock
                        WHERE store_id = ? AND product_id = ?
                        """)
                .params(product.storeId(), product.productId()).query(Counts.class).single();
    }

    void assertStock(int available, int held, int sold) {
        var now = counts();
        assertThat(List.of(now.available(), now.held(), now.sold())).containsExactly(available, held, sold);
    }

    List<String> events(String topic) {
        return jdbc.sql("SELECT payload::text FROM outbox WHERE event_key = ? AND topic = ? ORDER BY id")
                .params(product.eventKey(), topic).query(String.class).list();
    }

    ApiClient.Response reserve(String user, int qty) {
        return api.post("/api/cart/reserve", """
                {"store_id":"%s","product_id":"%s","qty":%d}""".formatted(product.storeId(), product.productId(), qty),
                "Authorization", "Bearer " + tokens.issue(user));
    }

    UUID held(int qty) {
        return reservations.reserve(product, List.of(new Request("u1", qty))).getFirst().orElseThrow().id();
    }

    void makeOverdue() {
        jdbc.sql("UPDATE reservation SET expires_at = now() - interval '1 second' WHERE product_id = ?")
                .param(product.productId()).update();
    }

    static <T> List<T> atOnce(List<Callable<T>> calls) throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<T>();
            for (var call : threads.invokeAll(calls)) {
                results.add(call.get());
            }
            return results;
        }
    }

    @Test
    void aThousandBuyersOfAHundredUnitsGetExactlyAHundred() throws Exception {
        seeder.seed(product, 100);

        var responses = atOnce(IntStream.range(0, 1000)
                .<Callable<ApiClient.Response>>mapToObj(n -> () -> reserve("user-" + n, 1)).toList());

        assertThat(responses).filteredOn(r -> r.status() == 201).hasSize(100)
                .extracting(r -> r.body().path("reservation_id").asString()).doesNotHaveDuplicates();
        assertThat(responses).filteredOn(r -> r.status() == 409 && r.error().equals("sold_out")).hasSize(900);
        assertStock(0, 100, 0);
    }

    @Test
    void mixedQuantitiesNeverOversell() throws Exception {
        seeder.seed(product, 100);

        var responses = atOnce(IntStream.range(0, 300)
                .<Callable<ApiClient.Response>>mapToObj(n -> () -> reserve("user-" + n, 1 + n % 7)).toList());

        assertThat(responses).allMatch(r -> r.status() == 201 || r.status() == 409);
        assertStock(0, 100, 0);
    }

    @Test
    void severalInstancesSharingTheDatabaseNeverOversell() throws Exception {
        seeder.seed(product, 50);
        var requests = Collections.nCopies(7, new Request("u", 1));

        // Straight to the transaction, without the queue that lines requests up inside one instance.
        var results = atOnce(Collections.<Callable<List<Optional<Reservations.Held>>>>nCopies(40,
                () -> reservations.reserve(product, requests)));

        assertThat(results.stream().flatMap(List::stream).filter(Optional::isPresent)).hasSize(50);
        assertStock(0, 50, 0);
    }

    @Test
    void aBigRequestThatDoesNotFitLeavesTheRestForSmallerOnes() {
        seeder.seed(product, 5);

        var results = reservations.reserve(product,
                List.of(new Request("a", 4), new Request("b", 3), new Request("c", 1), new Request("d", 1)));

        assertThat(results.stream().map(Optional::isPresent)).containsExactly(true, false, true, false);
        assertThat(events("inventory.stock.v1")).hasSize(2);
        assertStock(0, 5, 0);
    }

    @Test
    void answersInTheAgreedShape() {
        seeder.seed(product, 1);

        assertThat(api.post("/api/cart/reserve", "{}").status()).isEqualTo(401);
        assertThat(reserve("u1", 0).status()).isEqualTo(400);
        assertThat(reserve("u1", 2).status()).isEqualTo(409);
        var ok = reserve("u1", 1);
        assertThat(ok.status()).isEqualTo(201);
        assertThat(UUID.fromString(ok.body().path("reservation_id").asString())).isNotNull();
        assertThat(Instant.parse(ok.body().path("expires_at").asString())).isAfter(Instant.now());

        var unknown = api.post("/api/cart/reserve", "{\"store_id\":\"s1\",\"product_id\":\"never-seeded\",\"qty\":1}",
                "Authorization", "Bearer " + tokens.issue("u1"));
        assertThat(unknown.status()).isEqualTo(404);
    }

    @Test
    void confirmingTwiceSellsOnce() {
        seeder.seed(product, 10);
        var id = held(3);

        assertThat(reservations.confirm(id, "o1")).isEqualTo(Outcome.DONE);
        assertThat(reservations.confirm(id, "o1")).isEqualTo(Outcome.ALREADY_DONE);
        assertThat(reservations.confirm(id, "another-order")).isEqualTo(Outcome.REJECTED);
        assertThat(reservations.release(id, "o1", "payment_failed")).isEqualTo(Outcome.REJECTED);

        assertStock(7, 0, 3);
        assertThat(events("inventory.reservations.v1")).singleElement()
                .satisfies(event -> assertThat(Contracts.problems("reservation-confirmed", event)).isEmpty());
    }

    @Test
    void releasingTwicePutsTheUnitsBackOnce() {
        seeder.seed(product, 10);
        var id = held(3);

        assertThat(reservations.release(id, "o1", "payment_failed")).isEqualTo(Outcome.DONE);
        assertThat(reservations.release(id, "o1", "payment_failed")).isEqualTo(Outcome.ALREADY_DONE);
        assertThat(reservations.confirm(id, "o1")).isEqualTo(Outcome.REJECTED);

        assertStock(10, 0, 0);
        assertThat(events("inventory.reservations.v1")).singleElement()
                .satisfies(event -> assertThat(Contracts.problems("reservation-released", event)).isEmpty());
    }

    @Test
    void anUnknownReservationIsRejected() {
        assertThat(reservations.confirm(UUID.randomUUID(), "o1")).isEqualTo(Outcome.REJECTED);
    }

    @Test
    void onlyOverdueReservationsExpireAndTheirUnitsCanBeBoughtAgain() {
        seeder.seed(product, 250);
        IntStream.range(0, 230).forEach(n -> held(1));
        makeOverdue();
        var stillOpen = held(20);

        assertThat(reserve("late", 1).status()).isEqualTo(409);
        expiry.sweep();

        assertStock(230, 20, 0);
        assertThat(reserve("late", 1).status()).isEqualTo(201);
        assertThat(reservations.confirm(stillOpen, "o1")).isEqualTo(Outcome.DONE);
        assertThat(events("inventory.reservations.v1")).hasSize(231)
                .allSatisfy(event -> assertThat(event).containsAnyOf("expired", "ReservationConfirmed"));
        assertThat(Contracts.problems("reservation-released", events("inventory.reservations.v1").getFirst()))
                .isEmpty();
    }

    /** A paid order may take expired units back, so confirm can win even after expiry. Release never can. */
    @Test
    void confirmReleaseAndExpiryAtTheSameMomentHaveOneResult() throws Exception {
        for (int round = 0; round < 30; round++) {
            seeder.seed(product, 1);
            var id = held(1);
            makeOverdue();

            var results = atOnce(List.<Callable<Boolean>>of(
                    () -> reservations.confirm(id, "o1") == Outcome.DONE,
                    () -> reservations.release(id, "o1", "payment_failed") == Outcome.DONE,
                    () -> reservations.expire(product, 100) == 1));

            assertThat(results.subList(0, 2)).containsOnlyOnce(true);
            assertStock(results.getFirst() ? 0 : 1, 0, results.getFirst() ? 1 : 0);
        }
    }

    @Test
    void aPaidOrderTakesExpiredUnitsBackOnlyIfSomeAreLeft() {
        seeder.seed(product, 2);
        var first = held(2);
        makeOverdue();
        expiry.sweep();
        assertThat(reservations.confirm(first, "o1")).isEqualTo(Outcome.DONE);
        assertThat(reservations.confirm(first, "o1")).isEqualTo(Outcome.ALREADY_DONE);
        assertStock(0, 0, 2);

        seeder.seed(product, 2);
        var second = held(2);
        makeOverdue();
        expiry.sweep();
        held(1);
        assertThat(reservations.confirm(second, "o2")).isEqualTo(Outcome.REJECTED);
        assertStock(1, 1, 0);
    }

    ApiClient.Response startCheckout(Object id, String user) {
        return api.post("/internal/reservations/" + id + "/checkout", "",
                "Authorization", "Bearer " + tokens.issue(user));
    }

    Instant expiresAt(UUID id) {
        return jdbc.sql("SELECT expires_at FROM reservation WHERE id = ?").param(id)
                .query((row, n) -> row.getTimestamp(1).toInstant()).single();
    }

    @Test
    void startingCheckoutExtendsTheOwnersHoldOnce() {
        seeder.seed(product, 5);
        var id = held(2);
        jdbc.sql("UPDATE reservation SET expires_at = now() + interval '1 second' WHERE id = ?").param(id).update();

        assertThat(startCheckout(id, "someone-else").status()).isEqualTo(404);
        assertThat(startCheckout(UUID.randomUUID(), "u1").status()).isEqualTo(404);
        assertThat(expiresAt(id)).isBefore(Instant.now().plusSeconds(5));
        var started = startCheckout(id, "u1");
        assertThat(started.status()).isEqualTo(200);
        assertThat(started.body().path("qty").asInt()).isEqualTo(2);
        var extended = expiresAt(id);
        assertThat(extended).isAfter(Instant.now().plusSeconds(60));
        assertThat(startCheckout(id, "u1").status()).isEqualTo(200);
        assertThat(expiresAt(id)).isEqualTo(extended);

        makeOverdue();
        assertThat(startCheckout(id, "u1").status()).isEqualTo(409);
    }

    /** The sweep has already chosen the reservation when the checkout that extends it commits. */
    @Test
    void theSweepLeavesAReservationThatWasExtendedWhileItWaited() throws Exception {
        seeder.seed(product, 1);
        var id = held(1);
        makeOverdue();
        var swept = new CompletableFuture<Integer>();

        transactions.executeWithoutResult(status -> {
            jdbc.sql("UPDATE reservation SET expires_at = now() + interval '1 minute' WHERE id = ?").param(id).update();
            Thread.startVirtualThread(() -> swept.complete(reservations.expire(product, 100)));
            await().until(() -> jdbc.sql(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%EXPIRED%'")
                    .query(Integer.class).single() > 0);
        });

        assertThat(swept.get()).isZero();
        assertStock(0, 1, 0);
    }

    @Test
    void everythingAtOnceStillAddsUp() throws Exception {
        seeder.seed(product, 200);
        var ids = IntStream.range(0, 100).mapToObj(n -> held(1)).toList();
        makeOverdue();

        var calls = new ArrayList<Callable<Object>>();
        for (int i = 0; i < ids.size(); i++) {
            var id = ids.get(i);
            var order = "o" + i;
            calls.add(() -> reservations.confirm(id, order));
            calls.add(() -> reservations.release(id, order, "payment_timed_out"));
            calls.add(() -> reserve("user", 2).status());
            calls.add(() -> reservations.expire(product, 10));
        }
        Collections.shuffle(calls);
        atOnce(calls);

        var versions = events("inventory.stock.v1").stream()
                .map(event -> Integer.parseInt(event.replaceAll(".*\"version\": (\\d+).*", "$1"))).toList();
        assertThat(versions).isSorted().doesNotHaveDuplicates();
    }

    @Test
    void seedingAgainCancelsOpenReservations() {
        seeder.seed(product, 10);
        var old = held(4);
        seeder.seed(product, 5);

        assertThat(reservations.confirm(old, "o1")).isEqualTo(Outcome.REJECTED);
        assertStock(5, 0, 0);
    }
}
