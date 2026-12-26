package com.flashsale.ops;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Finds the period that a question in plain words is about, such as "Why did checkout errors spike at 20:03?". Only the
 * times matter, because an investigation always looks at the whole system.
 */
@Component
class Question {

    private static final Pattern TIME = Pattern.compile("""
            (?<date>\\d{4}-\\d\\d-\\d\\d[ T])?+(?<hour>\\d{1,2})(?<rest>:\\d\\d(:\\d\\d)?)(?<zone>Z|[+-]\\d\\d:\\d\\d)?\
            |(?<amount>\\d{1,4}) ?(?<unit>m|h)[a-z]* ago""", Pattern.CASE_INSENSITIVE);
    /** Read as a time of today, these words would quietly give the wrong answer. */
    private static final Pattern UNCLEAR = Pattern.compile("(?i)\\byesterday\\b|\\d ?[ap]\\.?m\\b");
    private static final Duration AROUND = Duration.ofMinutes(5);

    private final When when;

    Question(When when) {
        this.when = when;
    }

    /** Two times are a start and an end. One is the middle of ten minutes. Without any, it is the last ten minutes. */
    Period period(String text) {
        if (UNCLEAR.matcher(text).find()) {
            throw new IllegalArgumentException(
                    "Write the time as 20:03, and add the date for another day: 2026-12-25 20:03");
        }
        var times = times(text);
        if (times.isEmpty()) {
            return when.period(when.now().minus(AROUND.multipliedBy(2)), when.now());
        }
        if (times.size() > 1) {
            return when.period(times.getFirst(), times.get(1), null);
        }
        var middle = when.parse(times.getFirst());
        return when.period(middle.minus(AROUND), middle.plus(AROUND));
    }

    private static List<String> times(String text) {
        var times = new ArrayList<String>();
        var found = TIME.matcher(text);
        while (found.find()) {
            times.add(asWhenReadsIt(found));
        }
        return times;
    }

    private static String asWhenReadsIt(Matcher time) {
        if (time.group("amount") != null) {
            return time.group("amount") + time.group("unit").toLowerCase() + " ago";
        }
        var hour = "%02d".formatted(Integer.parseInt(time.group("hour")));
        return orEmpty(time.group("date")) + hour + time.group("rest") + orEmpty(time.group("zone"));
    }

    private static String orEmpty(String text) {
        return text == null ? "" : text.toUpperCase();
    }
}
