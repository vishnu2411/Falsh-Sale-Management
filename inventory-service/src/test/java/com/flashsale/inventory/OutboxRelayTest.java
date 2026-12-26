package com.flashsale.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flashsale.common.ProductKey;
import com.flashsale.common.Topics;
import com.flashsale.inventory.Reservations.Outcome;
import com.flashsale.inventory.Reservations.Request;
import com.flashsale.test.Contracts;
import com.flashsale.test.KafkaTestContainer;
import com.flashsale.test.PostgresContainer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long")
@Import({PostgresContainer.class, KafkaTestContainer.class})
class OutboxRelayTest {

    static final Duration SOON = Duration.ofSeconds(40);

    @Autowired
    JdbcClient jdbc;
    @Autowired
    StockSeeder seeder;
    @Autowired
    Reservations reservations;
    @Autowired
    JsonMapper json;
    @Autowired
    KafkaContainer kafka;
    @Autowired
    KafkaTemplate<String, String> template;
    @Autowired
    PostgreSQLContainer postgres;

    void waitUntilAllAreSent() {
        await().atMost(SOON).until(() -> jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL")
                .query(Integer.class).single() == 0);
    }

    List<JsonNode> stockEvents(String store) {
        return KafkaTestContainer.read(kafka, Topics.STOCK).stream().map(ConsumerRecord::value).map(json::readTree)
                .filter(event -> event.at("/data/store_id").asString().equals(store)).toList();
    }

    /** Every event arrived once, valid, and in version order for its product. */
    void assertCompleteAndInOrder(String store) {
        var last = new HashMap<String, Long>();
        var ids = new HashSet<String>();
        for (var event : stockEvents(store)) {
            assertThat(Contracts.problems("stock-changed", event.toString())).isEmpty();
            assertThat(ids.add(event.get("event_id").asString())).as("sent once").isTrue();
            var version = event.at("/data/version").asLong();
            var before = last.put(event.get("key").asString(), version);
            assertThat(before == null || before < version).as("in order").isTrue();
        }
        var stored = jdbc.sql("SELECT count(*) FROM outbox WHERE event_key LIKE ? AND topic = ?")
                .params(store + ":%", Topics.STOCK).query(Integer.class).single();
        assertThat(ids).hasSize(stored);
    }

    void buyAndCancelAtOnce(String store, int products, int buyers) throws Exception {
        for (int p = 0; p < products; p++) {
            seeder.seed(new ProductKey(store, "p" + p), 1000);
        }
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<Future<Outcome>>();
            for (int i = 0; i < buyers; i++) {
                var product = new ProductKey(store, "p" + i % products);
                results.add(threads.submit(() -> {
                    var held = reservations.reserve(product, List.of(new Request("u", 1))).getFirst().orElseThrow();
                    return reservations.release(held.id(), "o", "payment_failed");
                }));
            }
            for (var result : results) {
                assertThat(result.get()).isEqualTo(Outcome.DONE);
            }
        }
    }

    @Test
    void sendsEveryEventOnceAndInOrderForEachProduct() throws Exception {
        buyAndCancelAtOnce("ordered", 5, 300);

        waitUntilAllAreSent();
        assertCompleteAndInOrder("ordered");
    }

    @Test
    void twoCopiesOfTheServiceDoNotSendTwiceOrOutOfOrder() throws Exception {
        try (var second = new SpringApplicationBuilder(InventoryApplication.class).run(
                "--server.port=0", "--AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long",
                "--DATABASE_URL=" + postgres.getJdbcUrl(), "--DATABASE_USER=" + postgres.getUsername(),
                "--DATABASE_PASSWORD=" + postgres.getPassword(),
                "--KAFKA_BOOTSTRAP_SERVERS=" + kafka.getBootstrapServers())) {
            assertThat(second.isRunning()).isTrue();
            buyAndCancelAtOnce("two-copies", 5, 300);
            waitUntilAllAreSent();
        }
        assertCompleteAndInOrder("two-copies");
    }

    /** Selling must not depend on Kafka, and nothing may be lost while it is away. */
    @Test
    void sellsWhileKafkaIsDownAndSendsTheEventsAfterwards() throws Exception {
        waitUntilAllAreSent();
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(kafka.getContainerId()).exec();
        try {
            buyAndCancelAtOnce("outage", 2, 50);
            assertThat(jdbc.sql("SELECT count(*) FROM outbox WHERE event_key LIKE 'outage:%' AND published_at IS NULL")
                    .query(Integer.class).single()).isPositive();
        } finally {
            docker.unpauseContainerCmd(kafka.getContainerId()).exec();
        }

        waitUntilAllAreSent();
        // A send that was cut off may arrive twice, which consumers accept. The last word must still be right.
        for (int p = 0; p < 2; p++) {
            var key = "outage:p" + p;
            var newest = stockEvents("outage").stream().filter(event -> event.get("key").asString().equals(key))
                    .mapToLong(event -> event.at("/data/version").asLong()).max().orElseThrow();
            assertThat(newest).isEqualTo(jdbc.sql("SELECT version FROM stock WHERE store_id || ':' || product_id = ?")
                    .param(key).query(Long.class).single());
        }
    }

    void command(String type, ProductKey product, Object reservation, String order, String more) {
        var event = """
                {"event_id":"%s","type":"%s","schema_version":1,"occurred_at":"2026-12-24T14:30:00Z",
                 "correlation_id":"c","key":"%s","data":{"store_id":"%s","product_id":"%s",
                 "reservation_id":"%s","order_id":"%s","qty":1%s}}"""
                .formatted(UUID.randomUUID(), type, product.eventKey(), product.storeId(), product.productId(),
                        reservation, order, more);
        var schema = type.equals("ConfirmReservation") ? "confirm-reservation" : "release-reservation";
        assertThat(Contracts.problems(schema, event)).isEmpty();
        template.send(Topics.COMMANDS, product.eventKey(), event);
    }

    @Test
    void doesWhatCheckoutAsksOnceAndAnswers() {
        var product = new ProductKey("commands", "p");
        seeder.seed(product, 3);
        var ids = reservations.reserve(product, List.of(new Request("u", 1), new Request("u", 1), new Request("u", 1)))
                .stream().map(held -> held.orElseThrow().id()).toList();

        for (int i = 0; i < 2; i++) {
            command("ConfirmReservation", product, ids.get(0), "o0", "");
            command("ReleaseReservation", product, ids.get(1), "o1", ",\"reason\":\"payment_failed\"");
        }
        command("ConfirmReservation", product, ids.get(1), "o1", "");
        command("ConfirmReservation", product, UUID.randomUUID(), "o2", "");

        await().atMost(SOON).untilAsserted(() -> assertThat(KafkaTestContainer.read(kafka, Topics.RESERVATIONS).stream()
                .filter(message -> product.eventKey().equals(message.key())).map(ConsumerRecord::value)
                .map(json::readTree)
                .map(event -> {
                    var type = event.get("type").asString();
                    var schema = type.replaceAll("(?<=.)([A-Z])", "-$1").toLowerCase();
                    assertThat(Contracts.problems(schema, event.toString())).isEmpty();
                    return type + " " + event.at("/data/order_id").asString() + " "
                            + event.at("/data/reason").asString();
                })).containsExactly("ReservationConfirmed o0 ", "ReservationReleased o1 payment_failed",
                        "ReservationConfirmRejected o1 released", "ReservationConfirmRejected o2 not_found"));
        assertThat(jdbc.sql("SELECT available || '/' || held || '/' || sold FROM stock WHERE store_id = 'commands'")
                .query(String.class).single()).isEqualTo("1/1/1");
    }
}
