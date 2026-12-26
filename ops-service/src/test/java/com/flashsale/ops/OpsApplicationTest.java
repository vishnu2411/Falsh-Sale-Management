package com.flashsale.ops;

import static com.flashsale.ops.FakeMonitoring.json;
import static com.flashsale.ops.FakeMonitoring.line;
import static com.flashsale.ops.FakeMonitoring.series;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flashsale.common.Topics;
import com.flashsale.test.ApiClient;
import com.flashsale.test.Contracts;
import com.flashsale.test.KafkaTestContainer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long", "OPS_TOKEN=test-only-token"})
@Import(KafkaTestContainer.class)
class OpsApplicationTest {

    static final JsonMapper JSON = JsonMapper.shared();
    static final FakeMonitoring monitoring;

    static {
        try {
            monitoring = new FakeMonitoring();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void urls(DynamicPropertyRegistry registry) {
        registry.add("PROMETHEUS_URL", () -> monitoring.url);
        registry.add("LOKI_URL", () -> monitoring.url);
    }

    @Autowired
    KafkaTemplate<String, String> kafka;
    ApiClient api;

    @BeforeEach
    void reset(@LocalServerPort int port) {
        api = new ApiClient(port);
        monitoring.answers.clear();
        monitoring.queries.clear();
    }

    JsonNode rpc(String method, Object params) {
        var call = Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params);
        var response = api.post("/mcp", JSON.writeValueAsString(call),
                "Authorization", "Bearer test-only-token", "Accept", "application/json, text/event-stream");
        assertThat(response.status()).as(response.raw().body()).isEqualTo(200);
        return response.body().path("result");
    }

    /** Calls a tool as an AI app does. */
    JsonNode tool(String name, Map<String, ?> arguments) {
        var result = rpc("tools/call", Map.of("name", name, "arguments", arguments));
        var text = result.path("content").path(0).path("text").asString();
        assertThat(result.path("isError").asBoolean(false)).as(text).isFalse();
        return JSON.readTree(text);
    }

    String error(String name, Map<String, ?> arguments) {
        var result = rpc("tools/call", Map.of("name", name, "arguments", arguments));
        assertThat(result.path("isError").asBoolean()).isTrue();
        return result.path("content").path(0).path("text").asString();
    }

    String stock(String store, int available, int sold, int version, String reason, Instant at) {
        var event = """
                {"event_id":"%s","type":"StockChanged","schema_version":1,"occurred_at":"%s","correlation_id":"c",
                 "key":"%s:p1","data":{"store_id":"%s","product_id":"p1","initial":100,"available":%d,"held":0,
                 "sold":%d,"version":%d,"reason":"%s"}}""".formatted(UUID.randomUUID(), at, store, store,
                        available, sold, version, reason);
        assertThat(Contracts.problems("stock-changed", event)).isEmpty();
        return event;
    }

    @Test
    void suggestsWhatToRestockFromStockEvents() throws Exception {
        var store = "s-" + UUID.randomUUID();
        var now = Instant.now();
        for (var event : List.of(stock(store, 100, 0, 1, "seeded", now.minusSeconds(600)), "not json",
                stock(store, 20, 80, 2, "confirmed", now.minusSeconds(60)),
                stock(store, 20, 80, 2, "confirmed", now.minusSeconds(60)))) {
            kafka.send(Topics.STOCK, store + ":p1", event).get();
        }
        await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> {
            var body = api.get("/api/restock-suggestions?cover_minutes=60&store_id=" + store).body();
            assertThat(body.path("products_to_restock").asInt()).isEqualTo(1);
            var first = body.path("suggestions").path(0);
            assertThat(first.path("sold_last_hour").asInt()).isEqualTo(80);
            // 80 in 10 minutes is 480 an hour, and 20 are left.
            assertThat(first.path("suggested_quantity").asInt()).isBetween(400, 460);
        });
        assertThat(tool("restock_suggestions", Map.of("store", store)).toString()).contains("Sold 80 in 10 minutes");
    }

    @Test
    void refusesBadRestockQuestions() {
        for (var query : List.of("cover_minutes=0", "limit=x", "store_id=a%20b")) {
            assertThat(api.get("/api/restock-suggestions?" + query).status()).as(query).isEqualTo(400);
        }
    }

    @Test
    void onlyTheOperationsTokenOpensTheTools() {
        var body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}";
        for (var headers : List.of(new String[] {}, new String[] {"Authorization", "Bearer wrong"},
                new String[] {"Authorization", "Bearer "})) {
            for (var path : List.of("/mcp", "/mcp/", "//mcp", "/%6dcp", "/mcp;x=1")) {
                assertThat(api.post(path, body, headers).status()).as(path).isIn(400, 401, 404);
            }
        }
        assertThat(api.post("/mcp", body).error()).isEqualTo("unauthorized");
        assertThat(OpsSecurity.allowed("Bearer ", "")).as("no token is configured").isFalse();
    }

    @Test
    void listsItsTools() {
        var tools = rpc("tools/list", Map.of()).path("tools");
        assertThat(tools.valueStream().map(tool -> tool.path("name").asString()))
                .containsExactlyInAnyOrder("system_health",
                "investigate", "trace", "search_logs", "query_metrics", "restock_suggestions");
        assertThat(tools.valueStream()).allMatch(tool -> tool.path("annotations").path("readOnlyHint").asBoolean());
    }

    @Test
    void namesTheCauseWithTimesAndNumbers() {
        long eight = Instant.parse("2026-12-24T14:30:00Z").getEpochSecond();
        monitoring.answers.put("http_server_requests_seconds_count", List.of(
                // Nothing had failed before, so this counter begins in the middle.
                series(Map.of("service", "checkout-service", "uri", "/api/checkout", "status", "503"),
                        eight + 180, 40, eight + 185, 90)));
        monitoring.answers.put("caddy_http", List.of(
                series(Map.of("service", "edge", "status", "200"), eight - 605, 100, eight - 5, 700, eight + 100, 800),
                series(Map.of("service", "edge", "status", "502"), eight + 180, 10),
                series(Map.of("service", "edge", "status", "503"), eight + 185, 90)));
        monitoring.answers.put("process_start",
                List.of(series(Map.of("instance", "inventory:8080"), eight + 190, eight + 184)));
        monitoring.answers.put("up",
                List.of(series(Map.of("instance", "inventory:8080"), eight + 175, 0, eight + 180, 0, eight + 185, 1)));
        monitoring.answers.put("level=~", List.of(
                line("checkout", eight + 181, json("WARN", "Inventory did not answer: timeout after 3000 ms", "abc-1")),
                line("checkout", eight + 182,
                        json("WARN", "Inventory did not answer: timeout after 3001 ms", "abc-2"))));

        var report = tool("investigate", Map.of("from", "2026-12-24 20:00", "to", "2026-12-24 20:10"));

        assertThat(report.path("likely_causes").toString()).contains("inventory stopped and was started again",
                "logged no orderly shutdown",
                "from 2026-12-24 20:02:55 +05:30 to 2026-12-24 20:03:00 +05:30",
                "Checkout got no answer from the inventory service");
        var error = report.path("server_errors").path(0);
        assertThat(error.path("count").asInt()).isEqualTo(90);
        assertThat(error.path("before").asInt()).isZero();
        assertThat(error.path("worst_minute").asString()).isEqualTo("2026-12-24 20:03:00 +05:30: 90");
        assertThat(report.path("requests").asInt()).isEqualTo(200);
        assertThat(report.path("requests_before").asInt()).isEqualTo(600);
        assertThat(report.path("notes").toString()).contains("10 failed requests are in no service's own numbers");
        // Both lines say the same, apart from a number. The fake gives them once for each part of the period.
        assertThat(report.path("warnings_and_errors")).hasSize(1);
        assertThat(report.path("warnings_and_errors").path(0).path("example_correlation_id").asString())
                .isEqualTo("abc-1");
    }

    @Test
    void anyoneCanAskWhatWentWrongButSeesNoIds() {
        var order = UUID.randomUUID().toString();
        monitoring.answers.put("level=~", List.of(line("checkout", 100,
                json("WARN", "Inventory did not answer for " + order + " at 10.0.0.7", "secret-correlation"))));

        var answer = api.get("/api/incident-report?question=why%20did%20checkout%20fail%2010m%20ago%3F");

        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body().path("likely_causes").toString())
                .contains("Checkout got no answer from the inventory service", "(hidden) at (hidden)");
        assertThat(answer.raw().body()).doesNotContain(order, "10.0.0.7", "secret-correlation", "warnings_and_errors");
        assertThat(answer.body().path("notes").toString()).contains("The site got no requests in this period");
    }

    @Test
    void refusesQuestionsItCannotRead() {
        for (var question : List.of("yesterday", "at%2025:00", "x".repeat(201))) {
            var answer = api.get("/api/incident-report?question=" + question);
            assertThat(answer.status()).as(question).isEqualTo(400);
            assertThat(answer.error()).isEqualTo("invalid_request");
        }
        assertThat(monitoring.queries).isEmpty();
    }

    @Test
    void severalServicesWithoutADatabasePointToTheDatabaseServer() {
        monitoring.answers.put("level=~", List.of(
                line("checkout", 100, json("WARN", "The database is not available: timeout", "a")),
                line("inventory", 101, json("WARN", "The database is not available: timeout", "b")),
                line("inventory", 102, json("WARN", "POST /api/cart/reserve answered 503 after 5021 ms", "b")),
                line("inventory", 103, json("WARN", "POST /api/cart/reserve answered 201 after 4000 ms", "c"))));
        var report = tool("investigate", Map.of("from", "10m ago"));
        assertThat(report.path("likely_causes").path(0).path("cause").asString())
                .startsWith("PostgreSQL did not answer. checkout, inventory all lost it");
        assertThat(report.path("warnings_and_errors")).as("a slow success is no failure").hasSize(4);
    }

    @Test
    void waitingForConnectionsInABusySaleDoesNotBlameTheDatabaseServer() {
        long now = Instant.now().getEpochSecond();
        monitoring.answers.put("hikaricp", List.of(
                series(Map.of("service", "checkout-service"), now - 60, 12),
                series(Map.of("service", "inventory-service"), now - 60, 23)));
        var causes = tool("investigate", Map.of("from", "10m ago")).path("likely_causes");
        assertThat(causes).hasSize(1);
        assertThat(causes.path(0).path("cause").asString())
                .startsWith("checkout, inventory had to wait for database connections");
    }

    @Test
    void saysWhenNothingIsWrong() {
        var report = tool("investigate", Map.of("from", "10m ago"));
        assertThat(report.path("likely_causes")).isEmpty();
        assertThat(report.path("notes").toString()).contains("No rule matched", "no requests in this period");
    }

    @Test
    void followsAnOrderBackToItsReservation() {
        var order = UUID.randomUUID().toString();
        var reservation = UUID.randomUUID().toString();
        monitoring.answers.put(order, List.of(line("checkout", 200,
                json("INFO", "Order " + order + " created for reservation " + reservation +
                        " of user u1", "buy-0001"))));
        monitoring.answers.put(reservation, List.of(line("inventory", 100,
                json("INFO", "Reserved 1 of s1:p1 for user u1 as reservation " + reservation, "hold-0001"))));

        var log = tool("trace", Map.of("id", order)).path("log");

        assertThat(log.valueStream().map(line -> line.path("service").asString()).distinct())
                .containsExactly("inventory", "checkout");
        assertThat(log.path(0).path("correlation_id").asString()).isEqualTo("hold-0001");
    }

    @Test
    void textFromTheCallerCannotChangeTheQuery() {
        tool("search_logs", Map.of("text", "a\"} | b.c", "service", "checkout\"} or {", "level", "warn"));
        assertThat(monitoring.queries).containsExactly(
                "{service=~\"checkoutor\",level=\"WARN\"} |~ \"(?i)a\\\\\\\"\\\\} \\\\| b\\\\.c\"");
        assertThat(error("trace", Map.of("id", "abcdefgh\"} |~ \""))).contains("Not an ID");
    }

    @Test
    void explainsWhatIsWrongWithAQuestion() {
        assertThat(error("query_metrics", Map.of("promql", "broken("))).contains("parse error");
        assertThat(error("investigate", Map.of("from", "yesterday"))).contains("Cannot read the time");
        assertThat(error("investigate", Map.of("from", "2026-12-24 20:00", "to", "2026-12-24 19:00")))
                .contains("is empty");
        assertThat(error("search_logs", Map.of("from", "20h ago"))).contains("at most 6 hours");
    }

    @Test
    void showsHowTheSystemIsDoing() {
        monitoring.answers.put("up", List.of(series(Map.of("instance", "catalog:8080"), 1, 1),
                series(Map.of("instance", "checkout:8080"), 1, 0)));
        monitoring.answers.put("ALERTS",
                List.of(series(Map.of("alertname", "ServiceDown", "instance", "checkout:8080"), 1, 1)));
        var health = tool("system_health", Map.of());
        assertThat(health.path("services_up").toString()).contains("catalog");
        assertThat(health.path("services_down").toString()).contains("checkout");
        assertThat(health.path("alerts_firing").toString()).contains("ServiceDown checkout:8080");
    }
}
