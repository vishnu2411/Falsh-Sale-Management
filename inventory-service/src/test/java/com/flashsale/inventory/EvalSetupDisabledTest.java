package com.flashsale.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.flashsale.test.ApiClient;
import com.flashsale.test.PostgresContainer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "AUTH_TOKEN_SECRET=test-only-secret-that-is-32-bytes-long")
@Import(PostgresContainer.class)
class EvalSetupDisabledTest {

    @Test
    void setupDoesNotExistUnlessTheFlagIsOn(@LocalServerPort int port) {
        var response = new ApiClient(port).post("/api/eval/setup", """
                {"store_id":"s1","product_id":"p1","stock":1,"users":1}""");

        assertThat(response.status()).isEqualTo(404);
        assertThat(response.error()).isEqualTo("not_found");
    }
}
