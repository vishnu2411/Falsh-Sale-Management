package com.flashsale.checkout;

import com.flashsale.common.CorrelationId;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Stands in for a real payment provider, and behaves as badly as one: results come late, some are declined, some
 * webhooks are lost and some arrive twice. It calls the public webhook over HTTP with a signature, like anyone else.
 *
 * <p>Payments are saved in its own table, so a restart loses none.
 */
@Component
class MockPaymentProvider implements PaymentProvider {

    private static final Logger log = LoggerFactory.getLogger(MockPaymentProvider.class);
    private static final int BATCH = 200;
    private static final int MAX_ATTEMPTS = 50;

    private record Due(UUID orderId, UUID eventId, String outcome, String correlationId, int attempts) {
    }

    private final JdbcClient jdbc;
    private final WebhookSignature signature;
    private final PaymentProperties.Mock behaviour;
    private final Environment environment;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build();

    MockPaymentProvider(JdbcClient jdbc, WebhookSignature signature, PaymentProperties properties,
                        Environment environment) {
        this.jdbc = jdbc;
        this.signature = signature;
        this.behaviour = properties.mock();
        this.environment = environment;
    }

    @Override
    public void charge(UUID orderId, String correlationId) {
        var random = ThreadLocalRandom.current();
        var delay = random.nextLong(behaviour.minDelay().toMillis(), behaviour.maxDelay().toMillis() + 1);
        jdbc.sql("""
                        INSERT INTO mock_payment (order_id, event_id, outcome, correlation_id, next_delivery_at)
                        VALUES (:orderId, :eventId, :outcome, :correlationId, now() + :delay * interval '1 millisecond')
                        ON CONFLICT (order_id) DO NOTHING
                        """)
                .param("orderId", orderId).param("eventId", UUID.randomUUID())
                .param("outcome", random.nextDouble() < behaviour.declined() ? "failed" : "succeeded")
                .param("correlationId", correlationId).param("delay", delay)
                .update();
    }

    @Override
    public void refund(UUID orderId) {
        jdbc.sql("UPDATE mock_payment SET refunded_at = now() WHERE order_id = ? AND refunded_at IS NULL")
                .param(orderId).update();
    }

    /** Taking a payment also books its next try, so one that fails or is cut off by a crash comes round again. */
    @Scheduled(fixedDelay = 100)
    void deliverDue() {
        var due = jdbc.sql("""
                        UPDATE mock_payment
                        SET attempts = attempts + 1,
                            next_delivery_at = now() + least(attempts + 1, 30) * interval '1 second'
                        WHERE order_id IN (
                            SELECT order_id FROM mock_payment
                            WHERE delivered_at IS NULL AND next_delivery_at <= now() AND attempts < :maxAttempts
                            ORDER BY next_delivery_at LIMIT :limit FOR UPDATE SKIP LOCKED)
                        RETURNING order_id, event_id, outcome, correlation_id, attempts
                        """)
                .param("limit", BATCH).param("maxAttempts", MAX_ATTEMPTS).query(Due.class).list();
        for (var payment : due) {
            var random = ThreadLocalRandom.current();
            if (payment.attempts() == 1 && random.nextDouble() < behaviour.lost()) {
                continue;
            }
            int copies = random.nextDouble() < behaviour.repeated() ? 2 : 1;
            for (int i = 0; i < copies; i++) {
                Thread.startVirtualThread(() -> deliver(payment));
            }
        }
    }

    private void deliver(Due payment) {
        try {
            int status = sendWebhook(payment);
            if (status == HttpStatus.OK.value()) {
                jdbc.sql("UPDATE mock_payment SET delivered_at = now() WHERE order_id = ? AND delivered_at IS NULL")
                        .param(payment.orderId()).update();
            } else {
                log.warn("The webhook for order {} was answered with {}", payment.orderId(), status);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("The webhook for order {} was not delivered: {}", payment.orderId(), e.toString());
        }
    }

    /** @return the status of the answer */
    private int sendWebhook(Due payment) throws IOException, InterruptedException {
        var body = """
                {"event_id":"%s","order_id":"%s","payment_id":"mock-%s","status":"%s"}"""
                .formatted(payment.eventId(), payment.orderId(), payment.orderId(), payment.outcome())
                .getBytes(StandardCharsets.UTF_8);
        // The provider runs inside this service, so it calls whichever port the service is using.
        var url = "http://localhost:" + environment.getProperty("local.server.port") + "/api/payments/webhook";
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header(WebhookSignature.HEADER, signature.header(body))
                .header(CorrelationId.HEADER, payment.correlationId())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
