package com.flashsale.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.common.UserTokens;
import com.flashsale.test.ApiClient;
import com.flashsale.test.Contracts;
import com.flashsale.test.PostgresContainer;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Each step of an order, with the test in charge: the mock provider waits an hour, so it never interferes, and there
 * is no Kafka, so events stay in the outbox where the test can read them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long", "PAYMENT_WEBHOOK_SECRET=" + CheckoutApiTest.SECRET,
        "flashsale.payments.mock.min-delay=1h", "flashsale.payments.mock.max-delay=1h"})
@Import(PostgresContainer.class)
class CheckoutApiTest {

    static final String SECRET = "test-webhook-secret";
    static final FakeInventory INVENTORY = new FakeInventory();

    @DynamicPropertySource
    static void inventory(DynamicPropertyRegistry registry) {
        registry.add("flashsale.inventory-url", INVENTORY::url);
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    HikariDataSource database;
    @Autowired
    UserTokens tokens;
    @Autowired
    Orders orders;
    @Autowired
    Checkout checkout;
    ApiClient api;

    @LocalServerPort
    void port(int port) {
        api = new ApiClient(port);
    }

    ApiClient.Response checkout(String user, String key, String reservation) {
        return api.post("/api/checkout", "{\"reservation_id\":\"%s\"}".formatted(reservation),
                "Authorization", "Bearer " + tokens.issue(user), "Idempotency-Key", key);
    }

    UUID order() {
        var response = checkout("u1", UUID.randomUUID().toString(), INVENTORY.reservation(200));
        assertThat(response.status()).isEqualTo(201);
        assertThat(response.body().path("status").asString()).isEqualTo("PENDING_PAYMENT");
        return UUID.fromString(response.body().path("id").asString());
    }

    String status(UUID order) {
        return api.get("/api/orders/" + order, "Authorization", "Bearer " + tokens.issue("u1"))
                .body().path("status").asString();
    }

    static String signature(String secret, long time, String body) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            var hash = mac.doFinal((time + "." + body).getBytes(StandardCharsets.UTF_8));
            return "t=" + time + ",v1=" + HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    int webhook(String signature, String body) {
        return api.post("/api/payments/webhook", body, "X-Signature", signature).status();
    }

    int payment(UUID order, String status) {
        var body = "{ \"event_id\": \"e\",  \"order_id\":\"" + order + "\", \"status\":\"" + status + "\" }";
        return webhook(signature(SECRET, Instant.now().getEpochSecond(), body), body);
    }

    /** The types of the events saved for an order, in order, after checking each against its schema. */
    List<String> events(UUID order) {
        return jdbc.sql("""
                        SELECT payload->>'type' AS type, payload::text AS event FROM outbox
                        WHERE payload->'data'->>'order_id' = ? ORDER BY id
                        """)
                .param(order.toString())
                .query((row, n) -> {
                    var type = row.getString("type");
                    var schema = type.replaceAll("(?<=.)([A-Z])", "-$1").toLowerCase();
                    assertThat(Contracts.problems(schema, row.getString("event"))).isEmpty();
                    return type;
                }).list();
    }

    boolean refunded(UUID order) {
        return jdbc.sql("SELECT refunded_at IS NOT NULL FROM mock_payment WHERE order_id = ?").param(order)
                .query(Boolean.class).single();
    }

    void makeOld(UUID order) {
        jdbc.sql("UPDATE orders SET created_at = now() - interval '1 hour' WHERE id = ?").param(order).update();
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
    void manyCheckoutsOfOneReservationMakeOneOrderAndOneCharge() throws Exception {
        for (int round = 0; round < 5; round++) {
            var reservation = INVENTORY.reservation(200);

            // Half use one key, as a retrying client does. The rest each use their own.
            var responses = atOnce(IntStream.range(0, 60).<Callable<ApiClient.Response>>mapToObj(n ->
                    () -> checkout("u1", n % 2 == 0 ? "same-" + reservation : "key-" + n + reservation,
                            reservation)).toList());

            assertThat(responses).allMatch(r -> r.status() == 201);
            var ids = responses.stream().map(r -> r.body().path("id").asString()).distinct().toList();
            assertThat(ids).hasSize(1);
            assertThat(jdbc.sql("SELECT count(*) FROM orders WHERE reservation_id::text = ?").param(reservation)
                    .query(Integer.class).single()).isEqualTo(1);
            assertThat(jdbc.sql("SELECT count(*) FROM mock_payment WHERE order_id::text = ?").param(ids.getFirst())
                    .query(Integer.class).single()).isEqualTo(1);
        }
    }

    @Test
    void aKeyBelongsToOneUserAndOneReservation() throws Exception {
        var first = INVENTORY.reservation(200);
        var second = INVENTORY.reservation(200);
        assertThat(checkout("u1", "k1", first).status()).isEqualTo(201);

        assertThat(checkout("u1", "k1", second).status()).isEqualTo(422);
        assertThat(checkout("u2", "k1", second).status()).isEqualTo(201);

        var a = INVENTORY.reservation(200);
        var b = INVENTORY.reservation(200);
        var statuses = atOnce(List.<Callable<Integer>>of(
                () -> checkout("u1", "k2", a).status(), () -> checkout("u1", "k2", b).status()));
        assertThat(statuses).containsExactlyInAnyOrder(201, 422);
        assertThat(jdbc.sql("SELECT count(*) FROM orders WHERE reservation_id::text IN (?, ?)").params(a, b)
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void refusesReservationsThatInventoryRefuses() {
        assertThat(checkout("u1", "a", UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(checkout("u1", "a", "not-one-of-ours").status()).isEqualTo(404);
        assertThat(checkout("u1", "a", INVENTORY.reservation(409)).status()).isEqualTo(409);
        var down = checkout("u1", "a", INVENTORY.reservation(500));
        assertThat(down.status()).isEqualTo(503);
        assertThat(down.raw().headers().firstValue("Retry-After")).hasValue("1");
    }

    @Test
    void tellsCallersToTryAgainWhenNoDatabaseConnectionIsFree() throws Exception {
        var taken = new ArrayList<Connection>();
        try {
            while (taken.size() < database.getMaximumPoolSize()) {
                taken.add(database.getConnection());
            }
            var response = checkout("u1", "busy", INVENTORY.reservation(200));
            assertThat(response.status()).isEqualTo(503);
            assertThat(response.raw().headers().firstValue("Retry-After")).hasValue("1");
        } finally {
            for (var connection : taken) {
                connection.close();
            }
        }
    }

    @Test
    void checkoutNeedsATokenAKeyAndAReservation() {
        var bearer = "Bearer " + tokens.issue("u1");
        var body = "{\"reservation_id\":\"r1\"}";

        assertThat(api.post("/api/checkout", body, "Idempotency-Key", "k").status()).isEqualTo(401);
        assertThat(api.post("/api/checkout", body, "Authorization", bearer).status()).isEqualTo(400);
        assertThat(api.post("/api/checkout", "{}", "Authorization", bearer, "Idempotency-Key", "k").status())
                .isEqualTo(400);
    }

    @Test
    void ordersAreVisibleOnlyToTheirOwner() {
        var order = order();

        assertThat(status(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(api.get("/api/orders/" + order).status()).isEqualTo(401);
        assertThat(api.get("/api/orders/" + order, "Authorization", "Bearer " + tokens.issue("u2")).status())
                .isEqualTo(404);
        assertThat(api.get("/api/orders/o1", "Authorization", "Bearer " + tokens.issue("u1")).status()).isEqualTo(404);
    }

    @Test
    void acceptsOnlyCorrectlySignedRecentWebhooks() {
        long now = Instant.now().getEpochSecond();
        var paid = "{ \"order_id\":\"" + order() + "\", \"status\":\"succeeded\" }";

        assertThat(webhook(signature("wrong", now, paid), paid)).isEqualTo(401);
        assertThat(webhook(signature(SECRET, now, paid), paid.replace("succeeded", "failed"))).isEqualTo(401);
        assertThat(webhook(signature(SECRET, now - 301, paid), paid)).isEqualTo(401);
        assertThat(webhook(signature(SECRET, now + 302, paid), paid)).isEqualTo(401);
        assertThat(webhook("nonsense", paid)).isEqualTo(401);
        assertThat(api.post("/api/payments/webhook", paid).status()).isEqualTo(401);
        assertThat(webhook(signature(SECRET, now, paid), paid)).isEqualTo(200);
        assertThat(payment(UUID.randomUUID(), "succeeded")).isEqualTo(404);
        for (var body : new String[] {"", "null", "[1]", "{}", paid.replace("succeeded", "maybe")}) {
            assertThat(webhook(signature(SECRET, now, body), body)).as(body).isEqualTo(400);
        }
    }

    @Test
    void aRepeatedPaymentConfirmsOnce() throws Exception {
        var order = order();

        assertThat(atOnce(Collections.<Callable<Integer>>nCopies(30, () -> payment(order, "succeeded"))))
                .containsOnly(200);
        assertThat(status(order)).isEqualTo("PAID");
        atOnce(Collections.<Callable<Boolean>>nCopies(10, () -> {
            orders.stockSold(order);
            return true;
        }));
        assertThat(payment(order, "succeeded")).isEqualTo(200);
        assertThat(payment(order, "failed")).isEqualTo(200);

        assertThat(status(order)).isEqualTo("CONFIRMED");
        assertThat(events(order)).containsExactly("ConfirmReservation", "OrderConfirmed");
    }

    @Test
    void aDeclinedPaymentReturnsTheStockOnceAndALateOneIsRefunded() {
        var order = order();
        payment(order, "failed");
        payment(order, "failed");
        assertThat(status(order)).isEqualTo("CANCELLED");
        assertThat(events(order)).containsExactly("ReleaseReservation", "OrderCancelled");
        assertThat(refunded(order)).isFalse();

        payment(order, "succeeded");
        payment(order, "succeeded");
        checkout.finishOpenWork();
        checkout.finishOpenWork();

        assertThat(status(order)).isEqualTo("REFUNDED");
        assertThat(refunded(order)).isTrue();
        assertThat(events(order)).containsExactly("ReleaseReservation", "OrderCancelled", "OrderCancelled");
    }

    @Test
    void anUnpaidOrderTimesOut() {
        var fresh = order();
        var old = order();
        makeOld(old);

        checkout.finishOpenWork();

        assertThat(status(fresh)).isEqualTo("PENDING_PAYMENT");
        assertThat(status(old)).isEqualTo("CANCELLED");
        assertThat(events(old)).containsExactly("ReleaseReservation", "OrderCancelled");
    }

    @Test
    void aPaidOrderWithoutStockIsRefunded() {
        var order = order();
        payment(order, "succeeded");
        orders.stockGone(order);
        orders.stockGone(order);
        checkout.finishOpenWork();

        assertThat(status(order)).isEqualTo("REFUNDED");
        assertThat(refunded(order)).isTrue();
        assertThat(events(order)).containsExactly("ConfirmReservation", "OrderCancelled");
    }

    /** Whatever the order of arrival, money taken ends as either a sale or a refund, never both and never neither. */
    @Test
    void paymentAndTimeoutAtTheSameMomentNeverLoseTheMoney() throws Exception {
        for (int round = 0; round < 25; round++) {
            var order = order();

            atOnce(List.<Callable<Object>>of(() -> payment(order, "succeeded"), () -> {
                orders.timedOut(order);
                return true;
            }, () -> payment(order, "succeeded")));

            var sold = status(order).equals("PAID");
            checkout.finishOpenWork();
            assertThat(status(order)).isEqualTo(sold ? "PAID" : "REFUNDED");
            assertThat(refunded(order)).isEqualTo(!sold);
            assertThat(events(order)).containsExactly(sold ? new String[] {"ConfirmReservation"}
                    : new String[] {"ReleaseReservation", "OrderCancelled", "OrderCancelled"});
        }
    }

    @Test
    void asksForPaymentAgainAfterACrash() {
        var order = order();
        // As if the service stopped after saving the order and before calling the provider.
        jdbc.sql("DELETE FROM mock_payment WHERE order_id = ?").param(order).update();
        jdbc.sql("""
                        UPDATE orders SET payment_requested_at = NULL, created_at = now() - interval '10 seconds'
                        WHERE id = ?
                        """)
                .param(order).update();

        checkout.finishOpenWork();

        assertThat(jdbc.sql("SELECT count(*) FROM mock_payment WHERE order_id = ?").param(order)
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(orders.find(order, "u1").orElseThrow().status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }
}
