package com.flashsale.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CorrelationIdTest {

    @Test
    void workInsideOtherWorkGivesItsIdBack() {
        try (var request = CorrelationId.use("request")) {
            try (var order = CorrelationId.use("order")) {
                assertThat(CorrelationId.current()).isEqualTo("order");
            }
            assertThat(CorrelationId.current()).isEqualTo("request");
        }
        assertThat(CorrelationId.current()).isNotEqualTo("request");
    }
}
