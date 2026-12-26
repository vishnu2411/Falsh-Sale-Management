package com.flashsale.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class WhenTest {

    // 20:30 in India.
    final When when = new When(new OpsProperties("", "", "", ZoneId.of("Asia/Kolkata")),
            Clock.fixed(Instant.parse("2026-12-25T15:00:00Z"), ZoneOffset.UTC));

    @ParameterizedTest
    @CsvSource({
            "20:03,                     2026-12-25T14:33:00Z",
            "20:03:30,                  2026-12-25T14:33:30Z",
            "21:00,                     2026-12-24T15:30:00Z",
            "15m ago,                   2026-12-25T14:45:00Z",
            "2 hours ago,               2026-12-25T13:00:00Z",
            "now,                       2026-12-25T15:00:00Z",
            "2026-12-24 20:03,          2026-12-24T14:33:00Z",
            "2026-12-24T14:33:00Z,      2026-12-24T14:33:00Z",
            "2026-12-24T20:03:00+05:30, 2026-12-24T14:33:00Z"})
    void understandsTimesAsPeopleWriteThem(String text, Instant time) {
        assertThat(when.parse(text)).isEqualTo(time);
    }

    @ParameterizedTest
    @CsvSource({"yesterday", "25:00", "''"})
    void saysWhatItCannotRead(String text) {
        assertThatThrownBy(() -> when.parse(text)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("20:03");
    }
}
