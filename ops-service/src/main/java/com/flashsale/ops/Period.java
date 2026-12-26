package com.flashsale.ops;

import java.time.Duration;
import java.time.Instant;

/** A stretch of time that someone asks about. */
record Period(Instant from, Instant to) {

    /** How often Prometheus reads the services, and so the smallest step that shows anything new. */
    static final Duration SCRAPE = Duration.ofSeconds(5);
    private static final int MOST_POINTS = 400;

    Duration length() {
        return Duration.between(from, to);
    }

    /** The equally long period just before this one, to show what is normal. */
    Period before() {
        return new Period(from.minus(length()), from);
    }

    /** This period and the one before it as one, for a query that covers both. */
    Period withBefore() {
        return new Period(before().from(), to);
    }

    /** The distance between the points of a graph, which keeps their number in bounds however long the period is. */
    Duration step() {
        return Duration.ofSeconds(Math.max(SCRAPE.toSeconds(), length().toSeconds() / MOST_POINTS));
    }
}
