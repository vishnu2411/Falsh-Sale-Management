package com.flashsale.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.flashsale.test.ApiClient;
import com.flashsale.test.PostgresContainer;
import com.flashsale.test.RedisContainer;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The last test stops the database, so this context is not shared. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long")
@Import({PostgresContainer.class, RedisContainer.class})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProductCacheTest {

    @Autowired
    JdbcClient jdbc;
    @Autowired
    HikariDataSource database;
    @Autowired
    ProductCache cache;
    @Autowired
    GenericContainer<?> redis;
    @Autowired
    PostgreSQLContainer postgres;
    @LocalServerPort
    int port;
    final String store = "s-" + UUID.randomUUID();

    void setStock(int stock) {
        jdbc.sql("""
                INSERT INTO product_view VALUES (?, 'p', ?, 1, now())
                ON CONFLICT (store_id, product_id) DO UPDATE SET stock = excluded.stock""")
                .params(store, stock).update();
    }

    /** The stock shown and where it came from, such as "7 hit". */
    String shown() {
        var response = new ApiClient(port).get("/api/stores/" + store + "/products");
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.raw().headers().firstValue("Content-Type")).contains("application/json");
        return response.body().at("/products/0/stock").asInt() + " "
                + response.raw().headers().firstValue("X-Cache").orElseThrow();
    }

    void fill(int stock) {
        setStock(stock);
        // The first call to Redis may be slow enough to count as an outage.
        await().atMost(Duration.ofSeconds(10)).until(() -> shown().equals(stock + " hit"));
    }

    @Test
    void servesTheSavedListUntilTheStoreChanges() {
        fill(7);
        setStock(6);
        assertThat(shown()).isEqualTo("7 hit");

        cache.changed(List.of("another-store"));
        assertThat(shown()).isEqualTo("7 hit");
        cache.changed(List.of(store));
        assertThat(shown()).isEqualTo("6 miss");
        assertThat(shown()).isEqualTo("6 hit");
    }

    @Test
    void aSlowReaderCannotBringBackAnOldList() {
        fill(7);
        cache.changed(List.of(store));
        var slowReader = cache.find(store);
        setStock(6);
        cache.changed(List.of(store));
        cache.save(store, slowReader.change(), "{\"products\":[{\"stock\":7}]}");

        assertThat(shown()).isEqualTo("6 miss");
    }

    @Test
    void readsTheDatabaseWhileRedisHangs() {
        fill(7);
        setStock(6);
        RedisContainer.whileHanging(redis, () -> assertThat(shown()).isEqualTo("6 miss"));
    }

    /** The table is locked, so that every reader arrives while the first is still reading. */
    @Test
    void aCrowdReadsTheDatabaseOnce() throws Exception {
        fill(7);
        cache.changed(List.of(store));
        try (var threads = Executors.newVirtualThreadPerTaskExecutor(); var blocker = database.getConnection()) {
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("LOCK TABLE product_view");
            var readers = IntStream.range(0, 200).mapToObj(n -> threads.submit(this::shown)).toList();
            // The blocker itself and one reader, and it stays that way.
            await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(20))
                    .until(() -> database.getHikariPoolMXBean().getActiveConnections() == 2);
            blocker.rollback();
            for (var reader : readers) {
                assertThat(reader.get()).startsWith("7 ");
            }
        }
    }

    @Test
    @Order(Integer.MAX_VALUE)
    void showsTheLastListWhileTheDatabaseIsDown() {
        fill(7);
        cache.changed(List.of(store));
        var docker = postgres.getDockerClient();
        docker.killContainerCmd(postgres.getContainerId()).exec();

        assertThat(shown()).isEqualTo("7 stale");
        RedisContainer.whileHanging(redis, () -> assertThat(shown()).isEqualTo("7 stale"));
        assertThat(new ApiClient(port).get("/api/stores/never-seen/products").status()).isEqualTo(503);
    }
}
