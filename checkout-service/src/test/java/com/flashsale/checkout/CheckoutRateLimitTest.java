package com.flashsale.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.common.UserTokens;
import com.flashsale.test.ApiClient;
import com.flashsale.test.PostgresContainer;
import com.flashsale.test.RedisContainer;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long", "PAYMENT_WEBHOOK_SECRET=test-webhook-secret",
        "flashsale.rate-limit.burst=2", "flashsale.rate-limit.per-second=1"})
@Import({PostgresContainer.class, RedisContainer.class})
class CheckoutRateLimitTest {

    @Autowired
    UserTokens tokens;
    @LocalServerPort
    int port;

    @Test
    void limitsCheckoutsButNotPaymentResultsOrOrderStatus() {
        var api = new ApiClient(port);
        var auth = "Bearer " + tokens.issue("u-" + UUID.randomUUID());

        var checkouts = IntStream.range(0, 10).mapToObj(n ->
                api.post("/api/checkout", "{}", "Authorization", auth, "Idempotency-Key", "k")).toList();
        assertThat(checkouts.getFirst().status()).isEqualTo(400);
        assertThat(checkouts).anySatisfy(response -> {
            assertThat(response.status()).isEqualTo(429);
            assertThat(response.raw().headers().firstValue("Retry-After")).contains("1");
        });

        for (int i = 0; i < 10; i++) {
            assertThat(api.get("/api/orders/none", "Authorization", auth).status()).isEqualTo(404);
            assertThat(api.post("/api/payments/webhook", "{}", "Authorization", auth, "X-Signature", "x").status())
                    .isEqualTo(401);
        }
    }
}
