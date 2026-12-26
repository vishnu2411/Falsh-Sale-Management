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

/** Understands times and periods the way people write them in a question. */
@Component
class When {

    static final String FORMATS = "Such as '20:03' (the last time the clock showed that), '15m ago', "
            + "'2026-12-25 20:03' or '2026-12-25T20:03:00+05:30'";
    private static final Duration LONGEST = Duration.ofHours(6);
    private static final Pattern AGO = Pattern.compile("(\\d{1,4}) ?(m|h)[a-z]* ago");
    private static final Pattern CLOCK = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d(:[0-5]\\d)?");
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

    /**
     * @param to     the end, or null
     * @param length how long the period is if no end is given, or null to end now
     */
    Period period(String from, String to, Duration length) {
        var start = parse(from);
        return period(start, end(start, to, length));
    }

    /** Ends now at the latest. */
    Period period(Instant start, Instant end) {
        var now = now();
        var period = new Period(start, end.isAfter(now) ? now : end);
        if (!start.isBefore(period.to())) {
            throw new IllegalArgumentException("The period from %s to %s is empty. It is now %s"
                    .formatted(show(start), show(period.to()), show(now)));
        }
        if (period.length().compareTo(LONGEST) > 0) {
            throw new IllegalArgumentException("Ask for at most " + LONGEST.toHours() + " hours at a time");
        }
        return period;
    }

    private Instant end(Instant start, String to, Duration length) {
        if (to != null) {
            var time = to.strip();
            return CLOCK.matcher(time).matches() ? nextAfter(start, LocalTime.parse(time)) : parse(time);
        }
        return length != null ? start.plus(length) : now();
    }

    /** Seen from the start, not from now. An end that is still to come would otherwise be taken for yesterday's. */
    private Instant nextAfter(Instant start, LocalTime time) {
        var sameDay = start.atZone(zone).with(time);
        return (sameDay.toInstant().isAfter(start) ? sameDay : sameDay.plusDays(1)).toInstant();
    }

    String show(Instant time) {
        return SHOWN.format(time.atZone(zone));
    }
}
