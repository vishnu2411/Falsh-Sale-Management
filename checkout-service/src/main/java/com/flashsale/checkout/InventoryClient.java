package com.flashsale.checkout;

import com.flashsale.common.ApiException;
import com.flashsale.common.CorrelationId;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * The only direct call between services. Checkout must know right away whether the reservation is real, open and the
 * caller's own, and events arrive too late for that. Everything after it goes through Kafka.
 */
@Component
class InventoryClient {

    private static final Logger log = LoggerFactory.getLogger(InventoryClient.class);

    record Held(UUID reservationId, String storeId, String productId, int qty) {
    }

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(1)).build();
    private final String url;
    private final JsonMapper json;

    InventoryClient(@Value("${flashsale.inventory-url}") String url, JsonMapper json) {
        this.url = url;
        this.json = json;
    }

    /** Keeps the stock held while the user pays. Safe to repeat. */
    Held startCheckout(UUID reservationId, String userToken) {
        var request = HttpRequest.newBuilder(URI.create(url + "/internal/reservations/" + reservationId + "/checkout"))
                .timeout(Duration.ofSeconds(3))
                .header("Authorization", "Bearer " + userToken)
                .header(CorrelationId.HEADER, CorrelationId.current())
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        var response = send(request);
        return switch (response.statusCode()) {
            case 200 -> json.readValue(response.body(), Held.class);
            case 404 -> throw ApiException.notFound("Reservation");
            case 409 -> throw new ApiException(HttpStatus.CONFLICT, "reservation_ended",
                    "The reservation has expired or was released");
            default -> {
                log.warn("Inventory answered {}", response.statusCode());
                throw ApiException.unavailable("Inventory");
            }
        };
    }

    private HttpResponse<byte[]> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            log.warn("Inventory did not answer: {}", e.toString());
            throw ApiException.unavailable("Inventory");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiException.unavailable("Inventory");
        }
    }
}
