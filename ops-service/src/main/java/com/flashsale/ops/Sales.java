package com.flashsale.ops;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/**
 * How fast each product sells at each store. It is worked out from stock events and kept only in memory: after a
 * restart, reading the topic again gives the same result.
 */
@Component
class Sales {

    static final Duration WINDOW = Duration.ofHours(1);
    // Five units gone in three seconds do not mean 6,000 an hour, so never judge by less time than this.
    private static final Duration SHORTEST = Duration.ofMinutes(5);

    record Product(String storeId, String productId) {
    }

    /** @param inStock how long there was something to sell within the window */
    record Speed(Product product, int available, int sold, Duration inStock) {

        /**
         * Counts only the time in stock. A product that sold out in ten minutes would otherwise look slow for the
         * rest of the hour.
         */
        double perMinute() {
            var time = inStock.compareTo(SHORTEST) > 0 ? inStock : SHORTEST;
            return sold / (time.toMillis() / 60_000.0);
        }
    }

    private static class History {
        long version;
        int available;
        int soldInTotal;
        final TreeMap<Instant, Integer> sold = new TreeMap<>();
        /** When it came into stock (true) or sold out (false). */
        final TreeMap<Instant, Boolean> changes = new TreeMap<>();
    }

    private final Map<Product, History> histories = new HashMap<>();

    /** Repeated and old events have a version we already know, and change nothing. */
    synchronized void changed(Product product, int available, int soldInTotal, long version, boolean seeded, Instant at) {
        var history = histories.get(product);
        if (history != null && version <= history.version) {
            return;
        }
        // Setting up new stock starts from the beginning. So does a product we meet for the first time: we cannot know
        // when its earlier units were sold.
        boolean fresh = history == null || seeded;
        if (fresh) {
            history = new History();
            histories.put(product, history);
        } else if (soldInTotal > history.soldInTotal) {
            history.sold.merge(at.truncatedTo(ChronoUnit.MINUTES), soldInTotal - history.soldInTotal, Integer::sum);
        }
        if (fresh || (available > 0) != (history.available > 0)) {
            history.changes.put(at, available > 0);
        }
        history.version = version;
        history.available = available;
        history.soldInTotal = soldInTotal;

        var start = at.minus(WINDOW);
        history.sold.headMap(start.truncatedTo(ChronoUnit.MINUTES)).clear();
        // Keep the last change before the window, because it says how the window began.
        var before = history.changes.floorKey(start);
        if (before != null) {
            history.changes.headMap(before).clear();
        }
    }

    /** Every product that sold something in the last hour. */
    synchronized List<Speed> speeds(Instant now) {
        var start = now.minus(WINDOW);
        var speeds = new ArrayList<Speed>();
        histories.forEach((product, history) -> {
            int sold = history.sold.tailMap(start.truncatedTo(ChronoUnit.MINUTES)).values().stream()
                    .mapToInt(Integer::intValue).sum();
            if (sold > 0) {
                speeds.add(new Speed(product, history.available, sold, inStock(history, start, now)));
            }
        });
        return speeds;
    }

    private static Duration inStock(History history, Instant start, Instant now) {
        var total = Duration.ZERO;
        Instant since = null;
        for (var change : history.changes.entrySet()) {
            var at = change.getKey().isBefore(start) ? start : change.getKey();
            if (since != null) {
                total = total.plus(Duration.between(since, at));
            }
            since = change.getValue() ? at : null;
        }
        return since != null && since.isBefore(now) ? total.plus(Duration.between(since, now)) : total;
    }
}
