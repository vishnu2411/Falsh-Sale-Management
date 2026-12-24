package com.flashsale.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.test.ApiClient;
import com.flashsale.test.PostgresContainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long")
@Import(PostgresContainer.class)
class ProductControllerTest {

    @Autowired
    JdbcClient jdbc;
    @LocalServerPort
    int port;

    @Test
    void listsOnlyTheStoresProductsWithoutAToken() {
        jdbc.sql("""
                INSERT INTO product_view VALUES
                ('s1', 'p2', 0, 4, '2026-12-24T14:30:00Z'), ('s1', 'p1', 9, 1, '2026-12-24T14:30:00Z'),
                ('s2', 'p1', 5, 1, '2026-12-24T14:30:00Z')""").update();

        var response = new ApiClient(port).get("/api/stores/s1/products");

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.raw().body()).isEqualTo("""
                {"store_id":"s1","products":[\
                {"product_id":"p1","stock":9,"updated_at":"2026-12-24T14:30:00Z"},\
                {"product_id":"p2","stock":0,"updated_at":"2026-12-24T14:30:00Z"}]}""");
    }

    @Test
    void returnsAnEmptyListForAnUnknownStore() {
        var response = new ApiClient(port).get("/api/stores/nowhere/products");

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body().path("products")).isEmpty();
    }

    @Test
    void rejectsAMalformedStoreId() {
        assertThat(new ApiClient(port).get("/api/stores/a:b/products").status()).isEqualTo(400);
    }

    @Test
    void replacesAnUnsafeCorrelationId() {
        var api = new ApiClient(port);

        assertThat(api.get("/api/stores/s/products", "X-Correlation-ID", "abc-1").correlationId()).isEqualTo("abc-1");
        assertThat(api.get("/api/stores/s/products", "X-Correlation-ID", "x".repeat(65)).correlationId()).hasSize(36);
    }
}
