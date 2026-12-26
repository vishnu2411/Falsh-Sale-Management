package com.flashsale.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flashsale.common.ProductKey;
import com.flashsale.common.UserTokens;
import com.flashsale.test.PostgresContainer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

/** The dashboard and alerts use these names, and a renamed metric would leave a panel empty without any error. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long", "spring.test.metrics.export=true",
        "flashsale.stock-monitor-interval=100ms"})
@Import(PostgresContainer.class)
class MetricsTest {

    @Autowired
    UserTokens tokens;
    @Autowired
    StockSeeder seeder;
    @LocalServerPort
    int port;

    String metrics() throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/prometheus")).build());
    }

    static String send(HttpRequest request) throws Exception {
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    @Test
    void hasEverythingTheDashboardShowsAboutInventory() throws Exception {
        var product = new ProductKey("s1", "p-" + UUID.randomUUID());
        seeder.seed(product, 1);
        for (int i = 0; i < 2; i++) {
            send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/cart/reserve"))
                    .header("Authorization", "Bearer " + tokens.issue("u")).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"store_id\":\"s1\",\"product_id\":\"%s\",\"qty\":1}"
                            .formatted(product.productId()))).build());
        }

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(metrics())
                .containsPattern("flashsale_stock_level\\{[^}]*state=\"held\"[^}]*} [1-9]")
                .containsPattern("flashsale_stock_oversold\\{[^}]*} 0")
                .containsPattern("flashsale_reservations_total\\{[^}]*result=\"sold_out\"[^}]*} [1-9]")
                .containsPattern("http_server_requests_seconds_bucket\\{[^}]*uri=\"/api/cart/reserve\""));

        var known = metrics();
        var dashboard = Files.readString(Path.of("../deploy/monitoring/grafana/dashboards/flash-sale.json"));
        var names = Pattern.compile("flashsale_(stock|reserve|waiting|outbox|redis)[a-z_]*").matcher(dashboard);
        while (names.find()) {
            assertThat(known).contains(names.group());
        }
    }
}
