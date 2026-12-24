package com.flashsale.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.test.ApiClient;
import com.flashsale.test.Contracts;
import com.flashsale.test.PostgresContainer;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwtDecoder;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long", "flashsale.eval.enabled=true"})
@Import(PostgresContainer.class)
class EvalSetupTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    JwtDecoder tokens;
    ApiClient api;
    final String product = "p-" + UUID.randomUUID();

    @LocalServerPort
    void port(int port) {
        api = new ApiClient(port);
    }

    record Stock(int initial, int available, int held, int sold, long version) {
    }

    Stock stock(String store, String product) {
        return jdbc.sql("SELECT initial, available, held, sold, version FROM stock WHERE store_id = ? AND product_id = ?")
                .params(store, product).query(Stock.class).single();
    }

    List<String> events(String key) {
        return jdbc.sql("SELECT payload::text FROM outbox WHERE event_key = ? ORDER BY id")
                .param(key).query(String.class).list();
    }

    String body(int stock, int users) {
        return """
                {"store_id":"s1","product_id":"%s","stock":%d,"users":%d}""".formatted(product, stock, users);
    }

    @Test
    void seedsStockAndReturnsUsersWhoseTokensWork() {
        var response = api.post("/api/eval/setup", body(100, 3));

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body().path("users")).hasSize(3);
        for (var user : response.body().path("users")) {
            assertThat(tokens.decode(user.path("token").asString()).getSubject()).isEqualTo(user.path("id").asString());
        }
        assertThat(stock("s1", product)).isEqualTo(new Stock(100, 100, 0, 0, 1));
    }

    @Test
    void savesAnEventThatMatchesItsSchema() {
        api.post("/api/eval/setup", body(100, 1), "X-Correlation-ID", "trace-7");

        assertThat(events("s1:" + product)).singleElement().satisfies(event -> {
            assertThat(Contracts.problems("stock-changed", event)).isEmpty();
            assertThat(event).contains("\"trace-7\"", "\"seeded\"");
        });
    }

    @Test
    void seedingAgainReplacesTheStockAndKeepsTheVersionRising() {
        api.post("/api/eval/setup", body(100, 1));
        api.post("/api/eval/setup", body(5, 1));

        assertThat(stock("s1", product)).isEqualTo(new Stock(5, 5, 0, 0, 2));
    }

    @Test
    void simultaneousSetupsLeaveOneRowAndOneEventEach() throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Integer>> calls = IntStream.range(0, 20)
                    .<Callable<Integer>>mapToObj(n -> () -> api.post("/api/eval/setup", body(10, 0)).status()).toList();
            for (var call : threads.invokeAll(calls)) {
                assertThat(call.get()).isEqualTo(200);
            }
        }
        assertThat(stock("s1", product)).isEqualTo(new Stock(10, 10, 0, 0, 20));
        assertThat(events("s1:" + product)).hasSize(20);
    }

    @Test
    void acceptsNumericIds() {
        var response = api.post("/api/eval/setup", """
                {"store_id":1,"product_id":42,"stock":7,"users":1}""");

        assertThat(response.status()).isEqualTo(200);
        assertThat(stock("1", "42").available()).isEqualTo(7);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "not json", "{}",
            "{\"store_id\":\"s1\",\"product_id\":\"p\",\"stock\":-1,\"users\":1}",
            "{\"store_id\":\"s1\",\"product_id\":\"p\",\"users\":1}",
            "{\"store_id\":\"a:b\",\"product_id\":\"p\",\"stock\":1,\"users\":1}",
            "{\"store_id\":\"s1\",\"product_id\":\"p\",\"stock\":1,\"users\":50001}"})
    void rejectsBadRequests(String body) {
        var response = api.post("/api/eval/setup", body);

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.error()).isEqualTo("invalid_request");
        assertThat(response.body().path("correlation_id").asString()).isEqualTo(response.correlationId());
    }

    @Test
    void reserveChecksTheTokenThenTheBody() {
        var token = api.post("/api/eval/setup", body(1, 1)).body().path("users").path(0).path("token").asString();
        var good = """
                {"store_id":"s1","product_id":"%s","qty":1}""".formatted(product);

        assertThat(api.post("/api/cart/reserve", good).status()).isEqualTo(401);
        assertThat(api.post("/api/cart/reserve", good, "Authorization", "Bearer " + token + "x").status()).isEqualTo(401);
        assertThat(api.post("/api/cart/reserve", good.replace("1}", "0}"), "Authorization", "Bearer " + token).status())
                .isEqualTo(400);
        assertThat(api.post("/api/cart/reserve", good, "Authorization", "Bearer " + token).status()).isEqualTo(501);
    }
}
