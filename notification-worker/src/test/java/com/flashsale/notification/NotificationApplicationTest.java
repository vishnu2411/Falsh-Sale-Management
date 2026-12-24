package com.flashsale.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.test.ApiClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long")
class NotificationApplicationTest {

    @Test
    void reportsItsHealth(@LocalServerPort int port) {
        assertThat(new ApiClient(port).get("/actuator/health").status()).isEqualTo(200);
    }
}
