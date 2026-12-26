package com.flashsale.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flashsale.common.Topics;
import com.flashsale.test.ApiClient;
import com.flashsale.test.Contracts;
import com.flashsale.test.KafkaTestContainer;
import com.flashsale.test.PostgresContainer;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long")
@Import({PostgresContainer.class, KafkaTestContainer.class})
class NotificationApplicationTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    KafkaContainer broker;
    final String user = "u-" + UUID.randomUUID();

    String event(String type, String schema, String order, String more) {
        var event = """
                {"event_id":"%s","type":"%s","schema_version":1,"occurred_at":"2026-12-24T14:30:00Z",
                 "correlation_id":"c","key":"%s","data":{"store_id":"s","product_id":"p","reservation_id":"r",
                 "order_id":"%s","qty":2,"user_id":"%s"%s}}"""
                .formatted(UUID.randomUUID(), type, order, order, user, more);
        assertThat(Contracts.problems(schema, event)).isEmpty();
        return event;
    }

    void send(String... events) throws Exception {
        for (var event : events) {
            kafka.send(Topics.ORDERS, user, event).get();
        }
    }

    List<String> messages() {
        return jdbc.sql("SELECT message FROM notification WHERE user_id = ? ORDER BY order_id, kind").param(user)
                .query(String.class).list();
    }

    @Test
    void reportsItsHealth(@LocalServerPort int port) {
        assertThat(new ApiClient(port).get("/actuator/health").status()).isEqualTo(200);
    }

    @Test
    void tellsEachCustomerOnceHoweverOftenTheEventArrives() throws Exception {
        var confirmed = event("OrderConfirmed", "order-confirmed", "o1-" + user, "");
        send(confirmed, confirmed, "not json", confirmed,
                event("OrderCancelled", "order-cancelled", "o2-" + user,
                        ",\"reason\":\"payment_timed_out\",\"refunded\":false"),
                event("OrderCancelled", "order-cancelled", "o2-" + user,
                        ",\"reason\":\"out_of_stock_after_payment\",\"refunded\":true"));

        await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> assertThat(messages()).containsExactly(
                "Your order is confirmed. Items: 2.", "Your order was cancelled.",
                "Your order was cancelled. Your payment was refunded."));
        assertThat(KafkaTestContainer.read(broker, "notifications.dead-letters.v1"))
                .filteredOn(message -> user.equals(message.key())).hasSize(1);
    }

    /** A bug that hits one kind of order: the table refuses it until the constraint is gone. */
    @Test
    void replaysWhatItSetAsideOnceTheCauseIsFixed(@LocalServerPort int port) throws Exception {
        var api = new ApiClient(port);
        jdbc.sql("ALTER TABLE notification ADD CONSTRAINT bug CHECK (order_id NOT LIKE 'broken-%')").update();
        var broken = event("OrderConfirmed", "order-confirmed", "broken-" + user, "");
        try {
            send(broken, "never valid " + user);
            await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> assertThat(aside(api)).hasSize(2));
            assertThat(aside(api).getFirst().path("origin").asString()).isEqualTo(Topics.ORDERS);

            // Too early: nothing is lost, and it comes back.
            assertThat(api.post("/actuator/deadletters/replay", "").status()).isEqualTo(200);
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(aside(api)).hasSize(2)
                    .allMatch(letter -> letter.path("replays").asInt() == 1)
                    .allMatch(letter -> letter.path("origin").asString().equals(Topics.ORDERS)));
        } finally {
            jdbc.sql("ALTER TABLE notification DROP CONSTRAINT bug").update();
        }
        assertThat(messages()).isEmpty();

        api.post("/actuator/deadletters/replay", "");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(messages()).containsExactly("Your order is confirmed. Items: 2.");
            assertThat(aside(api)).hasSize(1).allMatch(letter -> letter.path("replays").asInt() == 2);
        });

        assertThat(api.post("/actuator/deadletters/discard", "").body().path("discarded").asInt()).isPositive();
        assertThat(aside(api)).isEmpty();
        // The copies went only to this service, not to the topic that others read too.
        assertThat(KafkaTestContainer.read(broker, Topics.ORDERS))
                .filteredOn(message -> user.equals(message.key())).hasSize(2);
        assertThat(api.post("/actuator/deadletters/other", "").status()).isBetween(400, 499);
    }

    /** This test's events among those waiting. */
    List<JsonNode> aside(ApiClient api) {
        return api.get("/actuator/deadletters").body().path("events").valueStream()
                .filter(letter -> user.equals(letter.path("key").asString())).toList();
    }
}
