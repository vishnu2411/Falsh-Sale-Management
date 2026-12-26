package com.flashsale.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class QuestionTest {

    // 20:30 in India.
    final Question question = new Question(new When(new OpsProperties("", "", "", ZoneId.of("Asia/Kolkata")),
            Clock.fixed(Instant.parse("2026-12-25T15:00:00Z"), ZoneOffset.UTC)));

    @ParameterizedTest
    @CsvSource({
            "Why did checkout errors spike at 20:03?,     2026-12-25T14:28:00Z, 2026-12-25T14:38:00Z",
            "what about 9:15?,                            2026-12-25T03:40:00Z, 2026-12-25T03:50:00Z",
            "Errors 30 Minutes ago,                       2026-12-25T14:25:00Z, 2026-12-25T14:35:00Z",
            "slow from 20:00 to 20:20,                    2026-12-25T14:30:00Z, 2026-12-25T14:50:00Z",
            // The end is still to come, so the period ends now.
            "between 20:25 and 20:35:30?,                 2026-12-25T14:55:00Z, 2026-12-25T15:00:00Z",
            "2026-12-24 23:55 to 00:10,                   2026-12-24T18:25:00Z, 2026-12-24T18:40:00Z",
            "on 2026-12-24 20:03 it failed,               2026-12-24T14:28:00Z, 2026-12-24T14:38:00Z",
            "2026-12-24T14:33:00Z,                        2026-12-24T14:28:00Z, 2026-12-24T14:38:00Z",
            "at 20:28 just now,                           2026-12-25T14:53:00Z, 2026-12-25T15:00:00Z",
            "how is it going,                             2026-12-25T14:50:00Z, 2026-12-25T15:00:00Z",
            "'',                                          2026-12-25T14:50:00Z, 2026-12-25T15:00:00Z"})
    void findsThePeriodInAQuestion(String text, Instant from, Instant to) {
        assertThat(question.period(text)).isEqualTo(new Period(from, to));
    }

    @ParameterizedTest
    @ValueSource(strings = {"yesterday at 20:03", "at 8:03 PM", "at 8 p.m.", "at 25:00", "at 2027-01-01 10:00",
            "from 10:00 to 20:00"})
    void refusesWhatItWouldMisread(String text) {
        assertThatThrownBy(() -> question.period(text)).isInstanceOf(IllegalArgumentException.class);
    }
}
