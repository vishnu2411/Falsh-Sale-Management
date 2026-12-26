package com.flashsale.ops;

import com.flashsale.common.ProductKey;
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

    /**
     * What a stock event says.
     *
     * @param soldInTotal since the stock was set up
     * @param seeded      true if this set up new stock
     */
    record Change(ProductKey product, int available, int soldInTotal, long version, boolean seeded, Instant at) {
    }

    /** @param inStock how long there was something to sell within the window */
    record Speed(ProductKey product, int available, int sold, Duration inStock) {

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

        void add(Change change) {
            boolean isFirst = version == 0;
            boolean inStock = change.available() > 0;
            // We cannot know when the units sold before the first event were sold.
            if (!isFirst && change.soldInTotal() > soldInTotal) {
                sold.merge(change.at().truncatedTo(ChronoUnit.MINUTES), change.soldInTotal() - soldInTotal,
                        Integer::sum);
            }
            if (isFirst || inStock != available > 0) {
                changes.put(change.at(), inStock);
            }
            version = change.version();
            available = change.available();
            soldInTotal = change.soldInTotal();
        }

        void forgetBefore(Instant start) {
            sold.headMap(start.truncatedTo(ChronoUnit.MINUTES)).clear();
            // Keep the last change before the window, because it says how the window began.
            var before = changes.floorKey(start);
            if (before != null) {
                changes.headMap(before).clear();
            }
        }

        int soldSince(Instant start) {
            return sold.tailMap(start.truncatedTo(ChronoUnit.MINUTES)).values().stream()
                    .mapToInt(Integer::intValue).sum();
        }

        Duration inStock(Instant start, Instant now) {
            var total = Duration.ZERO;
            Instant since = null;
            for (var change : changes.entrySet()) {
                var at = change.getKey().isBefore(start) ? start : change.getKey();
                if (since != null) {
                    total = total.plus(Duration.between(since, at));
                }
                since = change.getValue() ? at : null;
            }
            return since != null && since.isBefore(now) ? total.plus(Duration.between(since, now)) : total;
        }
    }

    private final Map<ProductKey, History> histories = new HashMap<>();

    /** Repeated and old events have a version we already know, and change nothing. */
    synchronized void changed(Change change) {
        var history = histories.computeIfAbsent(change.product(), product -> new History());
        if (change.version() <= history.version) {
            return;
        }
        if (change.seeded()) {
            // Setting up new stock starts from the beginning.
            history = new History();
            histories.put(change.product(), history);
        }
        history.add(change);
        history.forgetBefore(change.at().minus(WINDOW));
    }

    /** Every product that sold something in the last hour. */
    synchronized List<Speed> speeds(Instant now) {
        var start = now.minus(WINDOW);
        var speeds = new ArrayList<Speed>();
        histories.forEach((product, history) -> {
            int sold = history.soldSince(start);
            if (sold > 0) {
                speeds.add(new Speed(product, history.available, sold, history.inStock(start, now)));
            }
        });
        return speeds;
    }
}
