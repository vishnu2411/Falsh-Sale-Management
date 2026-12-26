package com.flashsale.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flashsale.common.EventReader;
import com.flashsale.common.Topics;
import com.flashsale.common.UserTokens;
import com.flashsale.test.ApiClient;
import com.flashsale.test.Contracts;
import com.flashsale.test.KafkaTestContainer;
import com.flashsale.test.PostgresContainer;
import java.time.Duration;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The mock provider at its worst, real webhooks over HTTP, and real Kafka in both directions. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long", "PAYMENT_WEBHOOK_SECRET=test-webhook-secret",
        "flashsale.payments.mock.min-delay=1ms", "flashsale.payments.mock.max-delay=300ms",
        "flashsale.payments.mock.declined=0.3", "flashsale.payments.mock.lost=0.3",
        "flashsale.payments.mock.repeated=0.5"})
@Import({PostgresContainer.class, KafkaTestContainer.class, PaymentsEndToEndTest.InventoryAnswers.class})
class PaymentsEndToEndTest {

    static final FakeInventory INVENTORY = new FakeInventory();

    @DynamicPropertySource
    static void inventory(DynamicPropertyRegistry registry) {
        registry.add("flashsale.inventory-url", INVENTORY::url);
    }

    /** Refuses every fifth sale and sends every answer twice. */
    @TestConfiguration
    static class InventoryAnswers {

        @Autowired
        KafkaTemplate<String, String> kafka;
        @Autowired
        EventReader events;
        int count;

        @KafkaListener(topics = Topics.COMMANDS, groupId = "fake-inventory", concurrency = "1")
        void receive(ConsumerRecord<String, String> message) {
            if (!events.read(message).type().equals("ConfirmReservation")) {
                return;
            }
            boolean refuse = ++count % 5 == 0;
            var answer = message.value()
                    .replace("ConfirmReservation", refuse ? "ReservationConfirmRejected" : "ReservationConfirmed")
                    .replace("\"qty\"", refuse ? "\"reason\": \"expired\", \"qty\"" : "\"qty\"");
            assertThat(Contracts.problems(refuse ? "reservation-confirm-rejected" : "reservation-confirmed",
                    answer)).isEmpty();
            kafka.send(Topics.RESERVATIONS, message.key(), answer);
            kafka.send(Topics.RESERVATIONS, message.key(), answer);
        }
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    UserTokens tokens;

    int count(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    @Test
    void everyOrderEndsAndTheMoneyAddsUp(@LocalServerPort int port) {
        var api = new ApiClient(port);
        var bearer = "Bearer " + tokens.issue("u1");
        for (int i = 0; i < 100; i++) {
            var response = api.post("/api/checkout", "{\"reservation_id\":\"" + INVENTORY.reservation(200) + "\"}",
                    "Authorization", bearer, "Idempotency-Key", UUID.randomUUID().toString());
            assertThat(response.status()).isEqualTo(201);
        }

        await().atMost(Duration.ofSeconds(60)).until(() -> count(
                "SELECT count(*) FROM orders WHERE status IN ('CONFIRMED', 'CANCELLED', 'REFUNDED')") == 100);

        for (var status : new String[] {"CONFIRMED", "CANCELLED", "REFUNDED"}) {
            assertThat(count("SELECT count(*) FROM orders WHERE status = '" + status + "'")).as(status).isPositive();
        }
        assertThat(count("""
                SELECT count(*) FROM orders o JOIN mock_payment p ON p.order_id = o.id
                WHERE (o.status = 'CONFIRMED') <> (p.outcome = 'succeeded' AND p.refunded_at IS NULL)
                   OR (o.status = 'CANCELLED') <> (p.outcome = 'failed')""")).isZero();
        assertThat(count("""
                SELECT count(*) FROM (SELECT payload->'data'->>'order_id' FROM outbox WHERE topic = 'checkout.orders.v1'
                                      GROUP BY 1 HAVING count(*) > 1) AS told_twice""")).isZero();
    }
}
