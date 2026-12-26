package com.flashsale.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flashsale.common.Topics;
import com.flashsale.test.ApiClient;
import com.flashsale.test.Contracts;
import com.flashsale.test.KafkaTestContainer;
import com.flashsale.test.PostgresContainer;
import com.flashsale.test.RedisContainer;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long")
@Import({PostgresContainer.class, KafkaTestContainer.class, RedisContainer.class})
class StockListenerTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    KafkaTemplate<String, String> kafka;
    @Autowired
    KafkaContainer broker;
    @LocalServerPort
    int port;
    final String store = "s-" + UUID.randomUUID();

    String event(String product, int available, long version) {
        var event = """
                {"event_id":"%s","type":"StockChanged","schema_version":1,"occurred_at":"2026-12-24T14:30:00Z",
                 "correlation_id":"c","key":"%s:%s","data":{"store_id":"%s","product_id":"%s","initial":100,
                 "available":%d,"held":%d,"sold":0,"version":%d,"reason":"reserved"}}"""
                .formatted(UUID.randomUUID(), store, product, store, product, available, 100 - available, version);
        assertThat(Contracts.problems("stock-changed", event)).isEmpty();
        return event;
    }

    /** One key for everything, so that all of a test's events share a partition and arrive in order. */
    void send(String... events) throws Exception {
        for (var event : events) {
            kafka.send(Topics.STOCK, store, event).get();
        }
    }

    void awaitStock(String product, int stock) {
        await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> assertThat(stock(product)).isEqualTo(stock));
    }

    Integer stock(String product) {
        return jdbc.sql("SELECT stock FROM product_view WHERE store_id = ? AND product_id = ?")
                .params(store, product).query(Integer.class).optional().orElse(null);
    }

    @Test
    void showsStockFromEvents() throws Exception {
        send(event("p", 7, 2));
        awaitStock("p", 7);

        var product = new ApiClient(port).get("/api/stores/" + store + "/products").body().at("/products/0");
        assertThat(product.path("stock").asInt()).isEqualTo(7);

        // The first call saved the list, and the next event must not leave it showing 7.
        send(event("p", 6, 3));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(
                new ApiClient(port).get("/api/stores/" + store + "/products").body().at("/products/0/stock").asInt())
                        .isEqualTo(6));
    }

    @Test
    void repeatedAndLateEventsChangeNothing() throws Exception {
        var newest = event("p", 3, 9);
        send(event("p", 8, 5), newest, newest, event("p", 6, 7), event("done", 1, 1));

        awaitStock("done", 1);
        assertThat(stock("p")).isEqualTo(3);
    }

    @Test
    void setsBadEventsAsideAndCarriesOn() throws Exception {
        send(event("before", 1, 1), "not json",
                event("p", 5, 1).replace("\"schema_version\":1", "\"schema_version\":9"),
                event("p", 4, 2).replace("\"available\":4", "\"available\":-4"), event("after", 2, 1));

        awaitStock("before", 1);
        awaitStock("after", 2);
        assertThat(stock("p")).isNull();
        var aside = KafkaTestContainer.read(broker, "catalog.dead-letters.v1").stream()
                .filter(message -> store.equals(message.key())).toList();
        assertThat(aside).hasSize(3).allSatisfy(message ->
                assertThat(message.headers().lastHeader("kafka_dlt-original-topic")).isNotNull());
    }

    /** PostgreSQL text cannot hold a zero character, so this event is readable but can never be saved. */
    @Test
    void anEventThatCannotBeSavedDoesNotTakeItsNeighboursWithIt() throws Exception {
        send(event("before", 1, 1), event("p", 5, 1).replace("\"product_id\":\"p\"", "\"product_id\":\"\\u0000\""),
                event("after", 2, 1));

        awaitStock("before", 1);
        awaitStock("after", 2);
        assertThat(KafkaTestContainer.read(broker, "catalog.dead-letters.v1"))
                .filteredOn(message -> store.equals(message.key())).hasSize(1);
    }

    /** While an event waits, newer ones arrive. Replaying the old one must not bring the old stock back. */
    @Test
    void aReplayedEventNeverReplacesANewerOne() throws Exception {
        jdbc.sql("ALTER TABLE product_view ADD CONSTRAINT bug CHECK (stock <> 42)").update();
        try {
            send(event("newer", 42, 2), event("only", 42, 2), event("newer", 41, 3));
            awaitStock("newer", 41);
        } finally {
            jdbc.sql("ALTER TABLE product_view DROP CONSTRAINT bug").update();
        }
        assertThat(stock("only")).isNull();

        assertThat(new ApiClient(port).post("/actuator/deadletters/replay", "").status()).isEqualTo(200);

        awaitStock("only", 42);
        assertThat(stock("newer")).isEqualTo(41);
    }

    @Test
    void rebuildsMissingAndWrongRowsFromKafka() throws Exception {
        send(event("missing", 8, 3), event("missing", 7, 4), event("wrong", 6, 2));
        awaitStock("missing", 7);
        awaitStock("wrong", 6);
        jdbc.sql("DELETE FROM product_view WHERE product_id = 'missing'").update();
        jdbc.sql("UPDATE product_view SET stock = 99, version = 50 WHERE product_id = 'wrong'").update();

        assertThat(new ApiClient(port).post("/actuator/rebuild", "").status()).isEqualTo(200);

        awaitStock("missing", 7);
        awaitStock("wrong", 6);
    }
}
