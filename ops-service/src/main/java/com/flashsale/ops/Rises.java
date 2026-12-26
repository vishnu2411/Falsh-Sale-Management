package com.flashsale.ops;

import com.flashsale.ops.MonitoringClient.Point;
import com.flashsale.ops.MonitoringClient.Series;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * How much counters rose. Prometheus's own increase() misses the first errors: a counter for an error that never
 * happened before does not exist until then.
 */
final class Rises {

    private Rises() {
    }

    /** One point for each time that the counter rose. */
    static List<Point> of(Series series, Period period) {
        var rises = new ArrayList<Point>();
        double previous = 0;
        for (var point : series.points()) {
            // A counter that went down belongs to a program that restarted, and counts from 0 again.
            double rise = point.value() >= previous ? point.value() - previous : point.value();
            previous = point.value();
            // What a counter had reached before the period says nothing about the period.
            boolean startingValue = point == series.points().getFirst() && !point.at().isAfter(period.from());
            if (rise > 0 && !startingValue && isWithin(point.at(), period)) {
                rises.add(new Point(point.at(), rise));
            }
        }
        return rises;
    }

    private static boolean isWithin(Instant time, Period period) {
        return time.isAfter(period.from()) && !time.isAfter(period.to());
    }

    static long total(List<Series> all, Period period) {
        return total(all.stream().flatMap(series -> of(series, period).stream()).toList());
    }

    static long total(List<Point> rises) {
        return Math.round(rises.stream().mapToDouble(Point::value).sum());
    }
}
