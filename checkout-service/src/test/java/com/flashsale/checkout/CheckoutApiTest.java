package com.flashsale.checkout;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.common.UserTokens;
import com.flashsale.test.ApiClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long", "PAYMENT_WEBHOOK_SECRET=" + CheckoutApiTest.SECRET})
class CheckoutApiTest {

    static final String SECRET = "test-webhook-secret";
    static final String PAID = "{ \"event_id\": \"e1\",  \"order_id\":\"o1\", \"status\":\"succeeded\" }";

    @Autowired
    UserTokens tokens;
    ApiClient api;

    @LocalServerPort
    void port(int port) {
        api = new ApiClient(port);
    }

    static String signature(String secret, long time, String body) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var hash = mac.doFinal((time + "." + body).getBytes(StandardCharsets.UTF_8));
        return "t=" + time + ",v1=" + HexFormat.of().formatHex(hash);
    }

    int webhook(String signature, String body) {
        return api.post("/api/payments/webhook", body, "X-Signature", signature).status();
    }

    @Test
    void acceptsOnlyCorrectlySignedRecentWebhooks() throws Exception {
        long now = Instant.now().getEpochSecond();

        // 501 means the signature and body were accepted. Phase 4 handles the result.
        assertThat(webhook(signature(SECRET, now, PAID), PAID)).isEqualTo(501);
        assertThat(webhook(signature("wrong", now, PAID), PAID)).isEqualTo(401);
        assertThat(webhook(signature(SECRET, now, PAID), PAID.replace("o1", "o2"))).isEqualTo(401);
        assertThat(webhook(signature(SECRET, now - 301, PAID), PAID)).isEqualTo(401);
        assertThat(webhook(signature(SECRET, now + 302, PAID), PAID)).isEqualTo(401);
        assertThat(webhook("nonsense", PAID)).isEqualTo(401);
        assertThat(api.post("/api/payments/webhook", PAID).status()).isEqualTo(401);
    }

    @Test
    void rejectsASignedWebhookWithABadBody() throws Exception {
        long now = Instant.now().getEpochSecond();

        for (var body : new String[] {"", "null", "[1]", "{}", PAID.replace("succeeded", "maybe")}) {
            assertThat(webhook(signature(SECRET, now, body), body)).as(body).isEqualTo(400);
        }
    }

    @Test
    void checkoutNeedsATokenAKeyAndAReservation() {
        var bearer = "Bearer " + tokens.issue("u1");
        var body = "{\"reservation_id\":\"r1\"}";

        assertThat(api.post("/api/checkout", body, "Idempotency-Key", "k").status()).isEqualTo(401);
        assertThat(api.post("/api/checkout", body, "Authorization", bearer).status()).isEqualTo(400);
        assertThat(api.post("/api/checkout", "{}", "Authorization", bearer, "Idempotency-Key", "k").status()).isEqualTo(400);
        assertThat(api.post("/api/checkout", body, "Authorization", bearer, "Idempotency-Key", "k").status()).isEqualTo(501);
    }

    @Test
    void ordersNeedATokenAndUnknownOnesAreNotFound() {
        assertThat(api.get("/api/orders/o1").status()).isEqualTo(401);
        assertThat(api.get("/api/orders/o1", "Authorization", "Bearer " + tokens.issue("u1")).status()).isEqualTo(404);
    }
}
