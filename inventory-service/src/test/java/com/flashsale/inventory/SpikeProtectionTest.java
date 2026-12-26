package com.flashsale.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.awaitility.Awaitility.await;

import com.flashsale.common.BusyException;
import com.flashsale.common.ProductKey;
import com.flashsale.common.RedisGuard;
import com.flashsale.common.UserTokens;
import com.flashsale.inventory.Reservations.Request;
import com.flashsale.test.ApiClient;
import com.flashsale.test.PostgresContainer;
import com.flashsale.test.RedisContainer;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long",
        "flashsale.rate-limit.burst=5", "flashsale.rate-limit.per-second=1",
        "flashsale.waiting-room.opens-at=10", "flashsale.waiting-room.admit-per-second=2"})
@Import({PostgresContainer.class, RedisContainer.class})
class SpikeProtectionTest {

    static final int CROWD = 10;

    @Autowired
    JdbcClient jdbc;
    @Autowired
    UserTokens tokens;
    @Autowired
    StockSeeder seeder;
    @Autowired
    Reservations reservations;
    @Autowired
    SoldOut soldOut;
    @Autowired
    WaitingRoom room;
    @Autowired
    TransactionTemplate transactions;
    @Autowired
    RedisGuard guard;
    @Autowired
    StringRedisTemplate template;
    @Autowired
    GenericContainer<?> redis;
    @LocalServerPort
    int port;
    final ProductKey product = new ProductKey("s1", "p-" + UUID.randomUUID());

    @BeforeEach
    void seed() {
        // Services leave Redis alone for a second after it failed, which another test may just have caused.
        await().until(() -> guard.call(() -> template.hasKey("any") != null, false));
        seeder.seed(product, 100);
    }

    ApiClient.Response reserve(String user, int qty) {
        return new ApiClient(port).post("/api/cart/reserve", """
                {"store_id":"%s","product_id":"%s","qty":%d}""".formatted(product.storeId(), product.productId(), qty),
                "Authorization", "Bearer " + tokens.issue(user));
    }

    BusyException refusal(String user, int crowd) {
        return catchThrowableOfType(BusyException.class, () -> room.enter(product, user, crowd));
    }

    @Test
    void oneUserCannotFloodButOthersAreNotAffected() throws Exception {
        var user = "flood-" + UUID.randomUUID();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = IntStream.range(0, 20).mapToObj(n -> threads.submit(() -> reserve(user, 1))).toList();
            int held = 0;
            for (var call : calls) {
                var response = call.get();
                if (response.status() == 201) {
                    held++;
                } else {
                    assertThat(response.status()).isEqualTo(429);
                    assertThat(response.error()).isEqualTo("rate_limited");
                    assertThat(response.raw().headers().firstValue("Retry-After")).contains("1");
                }
            }
            // The bucket holds 5. A slow machine may see a few more tokens come back.
            assertThat(held).isBetween(5, 8);
        }
        assertThat(reserve("calm-" + UUID.randomUUID(), 1).status()).isEqualTo(201);
        await().atMost(Duration.ofSeconds(5)).until(() -> reserve(user, 1).status() == 201);
    }

    @Test
    void answersSoldOutWithoutTheDatabaseAndForgetsWhenUnitsComeBack() {
        var held = reservations.reserve(product, List.of(new Request("u", 100))).getFirst().orElseThrow();
        // Changed behind the service's back, so a 409 can only come from memory.
        jdbc.sql("UPDATE stock SET available = 1, held = 99 WHERE product_id = ?").param(product.productId()).update();
        assertThat(soldOut.test(product)).isTrue();
        assertThat(reserve("a", 1).status()).isEqualTo(409);
        jdbc.sql("UPDATE stock SET available = 0, held = 100 WHERE product_id = ?").param(product.productId()).update();

        // Units returned through this copy of the service are on sale at once.
        jdbc.sql("UPDATE reservation SET expires_at = now() - interval '1 second' WHERE id = ?")
                .param(held.id()).update();
        await().atMost(Duration.ofSeconds(5)).until(() -> !soldOut.test(product));
        assertThat(reserve("b", 100).status()).isEqualTo(201);
        assertThat(soldOut.test(product)).isTrue();
        seeder.seed(product, 5);
        assertThat(reserve("c", 1).status()).isEqualTo(201);
    }

    @Test
    void anOldSoldOutAnswerDoesNotHideReturnedUnits() {
        long before = soldOut.restocks();
        // Units come back after we saw zero, and before we could remember it.
        transactions.executeWithoutResult(status -> soldOut.clearAfterCommit(product));
        transactions.executeWithoutResult(status -> soldOut.markAfterCommit(product, before));

        assertThat(soldOut.test(product)).isFalse();
    }

    @Test
    void theWaitingRoomIsFairAndKeepsPlaces() {
        assertThatCode(() -> room.enter(product, "early", CROWD - 1)).doesNotThrowAnyException();

        assertThat(refusal("a", CROWD)).hasMessageContaining("place");
        for (int i = 0; i < 6; i++) {
            refusal("b" + i, CROWD);
        }
        // Coming back early does not lose the place, and does not take a second one.
        assertThat(room(refusal("b5", CROWD))).isLessThanOrEqualTo(7);
        assertThat(room(refusal("last", CROWD))).isGreaterThan(room(refusal("b5", CROWD)));

        // It stays open for those inside it, also once the crowd is gone. Two are let in each second.
        await().atMost(Duration.ofSeconds(3)).until(() -> refusal("a", 0) == null);
        assertThat(refusal("last", 0)).isNotNull();
        await().atMost(Duration.ofSeconds(8)).until(() -> refusal("last", 0) == null);
        assertThat(refusal("new", 0)).isNull();
    }

    static long room(BusyException refusal) {
        assertThat(refusal).isNotNull();
        return refusal.position();
    }

    @Test
    void sellsCorrectlyWhileRedisHangs() {
        RedisContainer.whileHanging(redis, () -> {
            var user = "u-" + UUID.randomUUID();
            for (int i = 0; i < 10; i++) {
                assertThat(reserve(user, 10).status()).isEqualTo(201);
            }
            assertThat(reserve(user, 1).status()).isEqualTo(409);
            assertThat(refusal(user, CROWD)).isNull();
        });
    }
}
