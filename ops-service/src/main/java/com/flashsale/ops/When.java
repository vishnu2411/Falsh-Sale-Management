package com.flashsale.ops;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Understands times the way people write them in a question. */
@Component
class When {

    static final String FORMATS = "Such as '20:03' (the last time the clock showed that), '15m ago', "
            + "'2026-12-25 20:03' or '2026-12-25T20:03:00+05:30'";
    private static final Pattern AGO = Pattern.compile("(\\d{1,4}) ?(m|h)[a-z]* ago");
    private static final DateTimeFormatter SHOWN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss xxx");

    private final ZoneId zone;
    private final Clock clock;

    When(OpsProperties properties, Clock clock) {
        this.zone = properties.timeZone();
        this.clock = clock;
    }

    Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }

    Instant parse(String text) {
        var time = text.strip();
        var ago = AGO.matcher(time);
        try {
            if (time.equals("now")) {
                return now();
            }
            if (ago.matches()) {
                long amount = Long.parseLong(ago.group(1));
                return now().minus(ago.group(2).equals("h") ? Duration.ofHours(amount) : Duration.ofMinutes(amount));
            }
            if (time.length() <= 8) {
                var today = now().atZone(zone).with(LocalTime.parse(time));
                return (today.toInstant().isAfter(now()) ? today.minusDays(1) : today).toInstant();
            }
            var full = time.replace(' ', 'T');
            return full.matches(".*(Z|[+-]\\d\\d:\\d\\d)") ? OffsetDateTime.parse(full).toInstant()
                    : LocalDateTime.parse(full).atZone(zone).toInstant();
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Cannot read the time '" + time + "'. " + FORMATS);
        }
    }

    String show(Instant time) {
        return SHOWN.format(time.atZone(zone));
    }
}
